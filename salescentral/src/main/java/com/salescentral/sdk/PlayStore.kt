package com.salescentral.sdk

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingConfig
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.GetBillingConfigParams
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryProductDetailsResult
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.UnfetchedProduct
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Google Play Billing operations [PlayBillingConnector] needs, behind a
 * seam: a real [BillingClient] needs a device, so the JVM tests drive every
 * billing path (product queries, the purchase sheet's outcomes, the purchase
 * listener, acknowledge / consume results, the sweep) through a fake of this
 * interface instead. Production: [BillingClientPlayStore].
 *
 * Play's own value types ([BillingResult], [Purchase], [ProductDetails])
 * cross the seam unchanged. The first two are constructible off-device;
 * [ProductDetails]'s constructor is package-private, so the tests build one
 * by reflection from the JSON Play delivers (`FakePlayStore.productDetails`).
 */
internal interface PlayStore {

    /** Connect, or reuse the live connection. Throws [SalesError.Network] when Play is unreachable. */
    suspend fun ensureReady()

    /** Product details for [ids], all of one Play product [type] ([BillingClient.ProductType]). */
    suspend fun queryProductDetails(type: String, ids: List<String>): ProductQueryResult

    /**
     * What Play currently lists for [type]: active subscriptions, or one-time
     * products not yet consumed — Play's own record of what still needs
     * processing, which is why it doubles as the SDK's durable retry queue.
     */
    suspend fun queryPurchases(type: String): PurchasesQueryResult

    /** Open Play's purchase sheet (on the main thread). */
    suspend fun launchBillingFlow(
        activity: Activity,
        product: ProductDetails,
        offerToken: String?,
        obfuscatedAccountId: String?,
    ): BillingResult

    /** The country of the user's Play account, as Play says it. */
    suspend fun queryBillingCountry(): BillingCountryResult

    suspend fun acknowledge(purchaseToken: String): BillingResult

    suspend fun consume(purchaseToken: String): BillingResult

    /** Receives every `PurchasesUpdatedListener` callback. Set once, by the connector. */
    fun setPurchasesUpdatedListener(listener: (BillingResult, List<Purchase>?) -> Unit)

    /** Release the Play connection ([SalesCentral.reset]). */
    fun shutdown()
}

/** [PlayStore.queryProductDetails]'s answer: what Play returned, and why the rest came back empty. */
internal class ProductQueryResult(
    val billingResult: BillingResult,
    val products: List<ProductDetails>,
    /** Product id → Play's reason it was not returned (Play Billing 8+ reports these). */
    val unfetched: Map<String, String>,
)

/** [PlayStore.queryBillingCountry]'s answer: [countryCode] is Play's raw value, set only with an OK result. */
internal class BillingCountryResult(
    val billingResult: BillingResult,
    val countryCode: String?,
)

/** [PlayStore.queryPurchases]'s answer. */
internal class PurchasesQueryResult(
    val billingResult: BillingResult,
    val purchases: List<Purchase>,
)

/**
 * The production [PlayStore]: one [BillingClient] for the process, built by
 * [billingClientFactory] (the real builder below; the JVM tests hand in a
 * fake `BillingClient` subclass to drive the connection logic).
 */
internal class BillingClientPlayStore internal constructor(
    billingClientFactory: (PurchasesUpdatedListener) -> BillingClient,
    /** How long [ensureReady] waits for Play to answer a connection attempt. */
    private val connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
) : PlayStore {

    constructor(context: Context) : this({ listener ->
        BillingClient.newBuilder(context.applicationContext)
            .setListener(listener)
            // Play Billing 7 replaced the no-arg enablePendingPurchases() (removed in 8.0) with
            // this params form; enableOneTimeProducts() alone is Google's documented functional
            // equivalent of the old call, so pending-purchase behaviour is unchanged: one-time
            // products may go PENDING (the purchase returns PurchaseResult.Pending, the
            // observer uploads them once they resolve). Prepaid-plan pending transactions are
            // deliberately NOT opted into — that would be a behaviour change, not a migration.
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            // Play Billing 8+: re-establish a dropped connection inside the next API call
            // instead of failing it with SERVICE_DISCONNECTED — Google "strongly recommends"
            // it (developer.android.com/google/play/billing/integrate, "Automatically
            // re-establish a connection"). With it on, onBillingServiceDisconnected must not
            // call startConnection() itself.
            .enableAutoServiceReconnection()
            .build()
    })

    @Volatile
    private var purchasesUpdated: ((BillingResult, List<Purchase>?) -> Unit)? = null

    private val billingClient: BillingClient =
        billingClientFactory { result, purchases -> purchasesUpdated?.invoke(result, purchases) }

    private val connectMutex = Mutex()

    override fun setPurchasesUpdatedListener(listener: (BillingResult, List<Purchase>?) -> Unit) {
        purchasesUpdated = listener
    }

    /**
     * Connect once; afterwards automatic service reconnection keeps the
     * connection up. Never hangs (audit M1): Play dropping the service before
     * setup finished, or not answering within [connectTimeoutMs], ends the
     * attempt with [SalesError.Network] — it used to wait forever while
     * holding the connection lock, and every purchase / product load behind it.
     */
    override suspend fun ensureReady() {
        if (billingClient.isReady) return
        connectMutex.withLock {
            if (billingClient.isReady) return
            val deferred = CompletableDeferred<BillingResult>()
            billingClient.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    deferred.complete(result)
                }

                override fun onBillingServiceDisconnected() {
                    // After setup: automatic service reconnection restores the
                    // connection on the next call (Google: implement as a no-op).
                    // Before setup finished: this attempt is over.
                    SalesLog.debug(SalesLog.Category.OBSERVER, "billing service disconnected")
                    deferred.complete(
                        BillingResult.newBuilder()
                            .setResponseCode(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED)
                            .setDebugMessage("service disconnected before setup finished")
                            .build(),
                    )
                }
            })
            val result = withTimeoutOrNull(connectTimeoutMs) { deferred.await() }
                ?: throw SalesError.Network(
                    "Play Billing connection timed out after ${connectTimeoutMs / 1000}s",
                    billingResponseCode = BillingClient.BillingResponseCode.SERVICE_TIMEOUT,
                )
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                throw SalesError.Network(
                    "Play Billing connection failed: ${result.debugMessage} (${result.responseCode})",
                    billingResponseCode = result.responseCode,
                )
            }
            SalesLog.info(SalesLog.Category.OBSERVER, "Play Billing connected")
        }
    }

    /**
     * Play Billing 8 changed the product-details listener to deliver a
     * `QueryProductDetailsResult` (fetched + unfetched products) instead of a
     * bare list. The billing-ktx `queryProductDetails` suspend wrapper still
     * flattens that back to the list and drops the unfetched half, so this
     * bridges the raw async API directly to keep the per-product status codes
     * the connector logs.
     */
    override suspend fun queryProductDetails(type: String, ids: List<String>): ProductQueryResult {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                ids.map {
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(it)
                        .setProductType(type)
                        .build()
                },
            )
            .build()
        val deferred = CompletableDeferred<ProductQueryResult>()
        // `result` typed nullable on purpose: the library annotates it non-null,
        // but a failed query is not worth a crash if Play ever hands back none.
        billingClient.queryProductDetailsAsync(params) { billingResult, result: QueryProductDetailsResult? ->
            deferred.complete(
                ProductQueryResult(
                    billingResult = billingResult,
                    products = result?.productDetailsList.orEmpty(),
                    unfetched = result?.unfetchedProductList.orEmpty()
                        .associate { it.productId to unfetchedReason(it.statusCode) },
                ),
            )
        }
        return deferred.await()
    }

    private fun unfetchedReason(code: Int): String = when (code) {
        UnfetchedProduct.StatusCode.INVALID_PRODUCT_ID_FORMAT -> "invalid product id format"
        UnfetchedProduct.StatusCode.PRODUCT_NOT_FOUND -> "product not found"
        UnfetchedProduct.StatusCode.NO_ELIGIBLE_OFFER -> "no eligible offer"
        else -> "status $code"
    }

    override suspend fun queryPurchases(type: String): PurchasesQueryResult {
        val result = billingClient.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(type).build(),
        )
        return PurchasesQueryResult(result.billingResult, result.purchasesList)
    }

    override suspend fun launchBillingFlow(
        activity: Activity,
        product: ProductDetails,
        offerToken: String?,
        obfuscatedAccountId: String?,
    ): BillingResult {
        val paramsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(product)
        offerToken?.let { paramsBuilder.setOfferToken(it) }
        val flowBuilder = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(paramsBuilder.build()))
        // Stamp the purchase with our user id (the analog of Apple's
        // appAccountToken) — Google echoes it back on the purchase so the
        // server can tie webhooks to this user.
        obfuscatedAccountId?.let { flowBuilder.setObfuscatedAccountId(it) }
        return withContext(Dispatchers.Main) {
            billingClient.launchBillingFlow(activity, flowBuilder.build())
        }
    }

    override suspend fun queryBillingCountry(): BillingCountryResult {
        val deferred = CompletableDeferred<BillingCountryResult>()
        // `config` typed nullable: Play hands none with a failed result.
        billingClient.getBillingConfigAsync(GetBillingConfigParams.newBuilder().build()) { billingResult, config: BillingConfig? ->
            deferred.complete(BillingCountryResult(billingResult, config?.countryCode))
        }
        return deferred.await()
    }

    override suspend fun acknowledge(purchaseToken: String): BillingResult =
        billingClient.acknowledgePurchase(
            AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build(),
        )

    override suspend fun consume(purchaseToken: String): BillingResult =
        billingClient.consumePurchase(
            ConsumeParams.newBuilder().setPurchaseToken(purchaseToken).build(),
        ).billingResult

    override fun shutdown() {
        try {
            billingClient.endConnection()
        } catch (_: Exception) {
        }
    }

    internal companion object {
        const val CONNECT_TIMEOUT_MS: Long = 15_000
    }
}
