package com.salescentral.sdk

import android.app.Activity
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.awaitCancellation
import org.json.JSONObject
import java.util.Collections

/**
 * Scriptable [PlayStore] — stands in for Google Play's `BillingClient` in the
 * JVM tests, the way [FakeTransport] stands in for the network.
 *
 * Play's own value types are real: [BillingResult] comes from its public
 * builder and [Purchase] from its public `Purchase(originalJson, signature)`
 * constructor, which parses the JSON Play hands the device (field names as
 * the library reads them: `orderId`, `packageName`, `productId`,
 * `purchaseTime`, `purchaseState` — 0 purchased, 4 pending — `purchaseToken`,
 * `quantity`, `autoRenewing`, `acknowledged`, `obfuscatedAccountId`; see
 * [purchase]).
 */
internal class FakePlayStore : PlayStore {

    /** Every call, in order — e.g. `"acknowledge:tok-1"`, `"queryPurchases:subs"`. */
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Answer for [ensureReady]; throw to simulate Play being unreachable. */
    var ready: () -> Unit = {}

    /** What Play lists, per product type. Mutable: tests change it between sweeps. */
    val owned: MutableMap<String, MutableList<Purchase>> = mutableMapOf(
        BillingClient.ProductType.INAPP to mutableListOf(),
        BillingClient.ProductType.SUBS to mutableListOf(),
    )

    /** Response code for [queryPurchases], per product type (default OK). */
    val purchasesQueryCode: MutableMap<String, Int> = mutableMapOf()

    /**
     * When true, Play's purchase list does not reflect an acknowledge / consume
     * right away (Play's cache can lag; Google's own error-handling guide
     * names a stale cache for ITEM_ALREADY_OWNED / ITEM_NOT_OWNED).
     */
    var staleCache = false

    /** The next N acknowledge / consume calls never answer (Play hung); 0 = answer. */
    var hangAcknowledges = 0
    var hangConsumes = 0

    /** Purchase / product queries never answer while true. */
    var hangQueries = false

    /** Scripted acknowledge / consume answers, consumed in order; OK once exhausted. */
    val acknowledgeAnswers: ArrayDeque<Int> = ArrayDeque()
    val consumeAnswers: ArrayDeque<Int> = ArrayDeque()

    /** Every product-details query, as (Play product type, ids). */
    val productQueries: MutableList<Pair<String, List<String>>> = Collections.synchronizedList(mutableListOf())
    var productQueryCode: Int = BillingClient.BillingResponseCode.OK
    var unfetched: Map<String, String> = emptyMap()

    /** What Play's catalog holds (see [productDetails]); a query returns the ones it asked for, by type. */
    val catalog: MutableList<ProductDetails> = mutableListOf()

    /** Play's billing-config answer: response code and country (null = no config). */
    var billingCountryCode: Int = BillingClient.BillingResponseCode.OK
    var billingCountry: String? = null

    /** The country query never answers while true. */
    var hangBillingCountry = false

    /** Completes a hung country query (the late answer). */
    val lateBillingCountry = kotlinx.coroutines.CompletableDeferred<String?>()

    /** Every sheet opened, as `productId|offerToken|accountId`. */
    val launches: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** What opening the sheet answers; may [deliver] a listener callback first, as Play does. */
    var onLaunch: (ProductDetails) -> BillingResult = { result(BillingClient.BillingResponseCode.OK) }

    private var listener: ((BillingResult, List<Purchase>?) -> Unit)? = null

    override suspend fun ensureReady() {
        calls += "ensureReady"
        ready()
    }

    override suspend fun queryProductDetails(type: String, ids: List<String>): ProductQueryResult {
        calls += "queryProductDetails:$type:${ids.joinToString(",")}"
        if (hangQueries) awaitCancellation()
        productQueries += type to ids
        val found = catalog.filter { it.productType == type && it.productId in ids }
        return ProductQueryResult(result(productQueryCode), found, unfetched.filterKeys { it in ids })
    }

    override suspend fun queryPurchases(type: String): PurchasesQueryResult {
        calls += "queryPurchases:$type"
        if (hangQueries) awaitCancellation()
        val code = purchasesQueryCode[type] ?: BillingClient.BillingResponseCode.OK
        val list = if (code == BillingClient.BillingResponseCode.OK) synchronized(owned) { owned[type].orEmpty().toList() } else emptyList()
        return PurchasesQueryResult(result(code), list)
    }

    override suspend fun launchBillingFlow(
        activity: Activity,
        product: ProductDetails,
        offerToken: String?,
        obfuscatedAccountId: String?,
    ): BillingResult {
        calls += "launch:${product.productId}"
        launches += "${product.productId}|$offerToken|$obfuscatedAccountId"
        return onLaunch(product)
    }

    override suspend fun queryBillingCountry(): BillingCountryResult {
        calls += "queryBillingCountry"
        if (hangBillingCountry) return BillingCountryResult(result(BillingClient.BillingResponseCode.OK), lateBillingCountry.await())
        return BillingCountryResult(result(billingCountryCode), if (billingCountryCode == BillingClient.BillingResponseCode.OK) billingCountry else null)
    }

    override suspend fun acknowledge(purchaseToken: String): BillingResult {
        calls += "acknowledge:$purchaseToken"
        if (hangAcknowledges > 0) {
            hangAcknowledges--
            awaitCancellation()
        }
        val code = synchronized(acknowledgeAnswers) { acknowledgeAnswers.removeFirstOrNull() } ?: BillingClient.BillingResponseCode.OK
        if (code == BillingClient.BillingResponseCode.OK && !staleCache) markAcknowledged(purchaseToken)
        return result(code)
    }

    override suspend fun consume(purchaseToken: String): BillingResult {
        calls += "consume:$purchaseToken"
        if (hangConsumes > 0) {
            hangConsumes--
            awaitCancellation()
        }
        val code = synchronized(consumeAnswers) { consumeAnswers.removeFirstOrNull() } ?: BillingClient.BillingResponseCode.OK
        if (code == BillingClient.BillingResponseCode.OK && !staleCache) {
            // A consumed one-time product leaves Play's list (and can be bought again).
            synchronized(owned) { owned.values.forEach { list -> list.removeAll { it.purchaseToken == purchaseToken } } }
        }
        return result(code)
    }

    override fun setPurchasesUpdatedListener(listener: (BillingResult, List<Purchase>?) -> Unit) {
        this.listener = listener
    }

    override fun shutdown() {
        calls += "shutdown"
    }

    /** Deliver a `PurchasesUpdatedListener` callback, as Play does after the sheet closes. */
    fun deliver(code: Int, purchases: List<Purchase>? = null, debugMessage: String = "") {
        val l = listener ?: throw AssertionError("connector never registered a purchases listener")
        l(result(code, debugMessage), purchases)
    }

    fun own(type: String, purchase: Purchase) {
        synchronized(owned) { owned.getOrPut(type) { mutableListOf() } += purchase }
    }

    fun acknowledgeCalls(): List<String> = calls.filter { it.startsWith("acknowledge:") }
    fun consumeCalls(): List<String> = calls.filter { it.startsWith("consume:") }

    private fun markAcknowledged(token: String) {
        synchronized(owned) {
            for ((_, list) in owned) {
                val i = list.indexOfFirst { it.purchaseToken == token }
                if (i >= 0) {
                    val json = JSONObject(list[i].originalJson).put("acknowledged", true)
                    list[i] = Purchase(json.toString(), list[i].signature)
                }
            }
        }
    }

    companion object {
        /**
         * A Play [ProductDetails], built from the JSON Play delivers (the keys
         * the library parses: `productId`, `type`, `title`, `name`,
         * `description`, `subscriptionOfferDetails[].offerIdToken` /
         * `basePlanId` / `offerId` / `pricingPhases`). Its constructor is
         * package-private — this is the only way to get one off-device.
         */
        fun productDetails(productId: String, type: String, offerTokens: List<String> = emptyList()): ProductDetails {
            val json = JSONObject().apply {
                put("productId", productId)
                put("type", type)
                put("title", "$productId (GO AI)")
                put("name", productId)
                put("description", "")
                if (type == BillingClient.ProductType.SUBS) {
                    put(
                        "subscriptionOfferDetails",
                        org.json.JSONArray().apply {
                            offerTokens.forEachIndexed { i, token ->
                                put(
                                    JSONObject().apply {
                                        put("basePlanId", "base")
                                        if (i > 0) put("offerId", "offer-$i")
                                        put("offerIdToken", token)
                                        put(
                                            "pricingPhases",
                                            org.json.JSONArray().put(
                                                JSONObject()
                                                    .put("priceAmountMicros", 4_990_000)
                                                    .put("priceCurrencyCode", "USD")
                                                    .put("formattedPrice", "$4.99")
                                                    .put("billingPeriod", "P1W")
                                                    .put("recurrenceMode", 1),
                                            ),
                                        )
                                        put("offerTags", org.json.JSONArray())
                                    },
                                )
                            }
                        },
                    )
                }
            }
            val ctor = ProductDetails::class.java.getDeclaredConstructor(String::class.java)
            ctor.isAccessible = true
            return ctor.newInstance(json.toString())
        }

        fun result(code: Int, debugMessage: String = ""): BillingResult =
            BillingResult.newBuilder().setResponseCode(code).setDebugMessage(debugMessage).build()

        /**
         * A Play purchase as the device receives it. [state] is Play's JSON
         * `purchaseState` (0 purchased, 4 pending — what `Purchase.getPurchaseState()`
         * maps to PURCHASED / PENDING).
         */
        fun purchase(
            productId: String,
            token: String,
            state: Int = 0,
            acknowledged: Boolean = false,
            autoRenewing: Boolean = false,
            orderId: String? = "GPA.3300-0000-0000-00000",
            purchaseTime: Long = 1_790_000_000_000,
            accountId: String? = "u1",
        ): Purchase {
            val json = JSONObject().apply {
                orderId?.let { put("orderId", it) }
                put("packageName", "app.goai")
                put("productId", productId)
                put("purchaseTime", purchaseTime)
                put("purchaseState", state)
                put("purchaseToken", token)
                put("quantity", 1)
                put("autoRenewing", autoRenewing)
                put("acknowledged", acknowledged)
                accountId?.let { put("obfuscatedAccountId", it) }
            }
            return Purchase(json.toString(), "sig-$token")
        }
    }
}
