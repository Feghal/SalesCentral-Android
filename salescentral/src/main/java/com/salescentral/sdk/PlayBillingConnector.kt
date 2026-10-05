package com.salescentral.sdk

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owns the Google Play [BillingClient] — the Android analog of the iOS
 * SDK's StoreKit integration (`Product.products(for:)`, the purchase
 * dialog, and the `Transaction.updates` observer, in one class).
 *
 * Responsibilities:
 *  - load [ProductDetails] for the SKUs the admin registered (never
 *    hard-coded in app code),
 *  - drive the purchase dialog and upload the receipt to the backend,
 *  - observe out-of-band purchases (renewals, pending purchases resolving,
 *    purchases made while the app was off) and auto-upload them,
 *  - acknowledge/consume a purchase ONLY after the server accepted it —
 *    the analog of iOS finishing a transaction only after upload. An
 *    unacknowledged purchase is auto-refunded by Google after 3 days, so
 *    a purchase the backend never accepted is never silently kept.
 *
 * Owned by [SalesCentral]; you don't normally construct this directly.
 */
class PlayBillingConnector internal constructor(
    private val store: PlayStore,
    private val client: SalesClient,
    /** Called after an observed (out-of-band) purchase was applied server-side. */
    internal var onObservedPurchaseApplied: (suspend () -> Unit)? = null,
    /** Where the observer path and sweeps run. The tests hand in one on their scheduler. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    constructor(
        context: Context,
        client: SalesClient,
        onObservedPurchaseApplied: (suspend () -> Unit)? = null,
    ) : this(BillingClientPlayStore(context), client, onObservedPurchaseApplied)

    /**
     * The one in-flight purchase() call awaiting its listener callback.
     * Google's [PurchasesUpdatedListener] carries no correlation id back to
     * the [BillingClient.launchBillingFlow] call that triggered it, so
     * concurrent dialogs can't be told apart — [purchaseMutex] therefore
     * single-flights the whole purchase flow (Play shows at most one billing
     * dialog at a time anyway), and this field holds its awaiter. Purchases
     * that don't match it take the observer (auto-upload) path.
     */
    private val pendingLock = Any()
    private var activePurchase: PendingFlow? = null
    private val purchaseMutex = Mutex()

    private class PendingFlow(
        val productIds: Set<String>,
        val deferred: CompletableDeferred<PurchaseOutcome>,
    )

    private sealed class PurchaseOutcome {
        data class Purchased(val purchase: Purchase) : PurchaseOutcome()
        object Cancelled : PurchaseOutcome()
        object AlreadyOwned : PurchaseOutcome()
        data class Failed(val code: Int, val message: String) : PurchaseOutcome()
    }

    init {
        store.setPurchasesUpdatedListener { result, purchases -> onPurchasesUpdated(result, purchases) }
    }

    @Volatile
    private var observing = false

    // ------------------------------------------------------------------
    // Connection
    // ------------------------------------------------------------------

    /**
     * Start observing out-of-band purchases. Connects and sweeps existing
     * unacknowledged purchases (the analog of `Transaction.updates`
     * redelivering unfinished transactions on launch). Idempotent.
     */
    fun startObserving() {
        if (observing) return
        observing = true
        scope.launch {
            try {
                store.ensureReady()
                sweepUnacknowledged()
            } catch (e: Exception) {
                SalesLog.warn(SalesLog.Category.OBSERVER, "startObserving: ${e.message}")
                observing = false
            }
        }
    }

    /** Upload + finish any PURCHASED-but-unacknowledged purchases. */
    private suspend fun sweepUnacknowledged() {
        for (type in listOf(BillingClient.ProductType.INAPP, BillingClient.ProductType.SUBS)) {
            val result = store.queryPurchases(type)
            if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) continue
            for (purchase in result.purchases) {
                if (purchase.purchaseState == Purchase.PurchaseState.PURCHASED && !purchase.isAcknowledged) {
                    handleObservedPurchase(purchase)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Products
    // ------------------------------------------------------------------

    /**
     * Resolve admin-registered SKUs into Play [ProductDetails]. Splits the
     * query by the catalog's product type because Play requires the type up
     * front ([SalesProduct.playProductType]: `auto_renewable_subscription` →
     * SUBS; `consumable`, `non_consumable` and `non_renewing_subscription` →
     * INAPP). A SKU of a type this SDK does not know (or missing from the
     * catalog) is asked for under both — Play returns it under the one it
     * has. The returned list preserves [ids] order.
     */
    suspend fun loadProducts(ids: List<String>): List<ProductDetails> {
        if (ids.isEmpty()) return emptyList()
        store.ensureReady()
        val catalog = client.configuredProducts.associateBy { it.productId }
        val playType = ids.associateWith { catalog[it]?.playProductType }
        val subs = ids.filter { playType[it] != BillingClient.ProductType.INAPP }
        val inapp = ids.filter { playType[it] != BillingClient.ProductType.SUBS }

        val found = mutableMapOf<String, ProductDetails>()
        val unfetched = mutableMapOf<String, String>()
        suspend fun query(type: String, productIds: List<String>) {
            if (productIds.isEmpty()) return
            val result = store.queryProductDetails(type, productIds)
            if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                throw SalesError.Network(
                    "Play product query failed: ${result.billingResult.debugMessage} " +
                        "(${result.billingResult.responseCode})",
                )
            }
            result.products.forEach { found[it.productId] = it }
            unfetched += result.unfetched
        }
        query(BillingClient.ProductType.SUBS, subs)
        query(BillingClient.ProductType.INAPP, inapp)

        if (ids.any { it !in found }) {
            // Play Billing 8+ reports WHY a product came back empty (unknown id, wrong
            // type, no eligible offer) instead of silently omitting it — surface that
            // per id so a misregistered SKU is diagnosable from the log alone. (A SKU
            // asked for under both types is unfetched under one even when found.)
            val missing = ids.filter { it !in found }.sorted()
            SalesLog.warn(
                SalesLog.Category.STORE,
                "loadProducts — Google Play did not return: " +
                    missing.joinToString(", ") { id -> unfetched[id]?.let { "$id ($it)" } ?: id },
            )
        }
        return ids.mapNotNull { found[it] }
    }

    // ------------------------------------------------------------------
    // Purchase (end-to-end)
    // ------------------------------------------------------------------

    /**
     * Drive Google Play's purchase dialog, upload the receipt to the
     * SalesCentral backend, apply effects on the user, acknowledge/consume
     * the purchase so Google doesn't refund it, and return the outcome.
     *
     * Single-flight: concurrent calls queue on [purchaseMutex] and run one
     * dialog at a time. Play can't attribute a listener callback to a
     * specific launchBillingFlow call, so overlapping dialogs would make
     * outcomes (especially cancellations) ambiguous — and Play only shows
     * one billing sheet at a time anyway.
     *
     * [offerToken] selects a specific subscription offer; when null the
     * first offer is used (the base plan for single-offer products).
     *
     * Throws [SalesError.Network] / [SalesError.InvalidState] for failures
     * BEFORE Play charged anything (connection, product/offer lookup, a
     * non-OK dialog launch), and [SalesError.ReceiptUpload] when Play
     * completed the purchase but the receipt upload failed — the one
     * failure where the user is already charged; see that error's doc for
     * how the observer retries it.
     */
    suspend fun purchase(
        activity: Activity,
        product: ProductDetails,
        offerToken: String? = null,
    ): PurchaseResult {
        val token = if (product.productType == BillingClient.ProductType.SUBS) {
            offerToken
                ?: product.subscriptionOfferDetails?.firstOrNull()?.offerToken
                ?: throw SalesError.InvalidState("product_has_no_offers:${product.productId}")
        } else {
            null
        }
        return purchaseFlow(product.productId) { accountId ->
            store.launchBillingFlow(activity, product, token, accountId)
        }
    }

    /**
     * [purchase] minus the [ProductDetails] handling: [launch] opens Play's
     * sheet (stamped with the account id it is handed) and returns Play's
     * launch result. Internal so the JVM tests can drive the whole flow
     * without a `ProductDetails`, which cannot be constructed off-device.
     */
    internal suspend fun purchaseFlow(
        productId: String,
        launch: suspend (obfuscatedAccountId: String?) -> BillingResult,
    ): PurchaseResult = purchaseMutex.withLock {
        store.ensureReady()
        SalesLog.info(SalesLog.Category.STORE, "purchase($productId) — opening Play dialog")

        val flow = PendingFlow(setOf(productId), CompletableDeferred())
        synchronized(pendingLock) { activePurchase = flow }
        try {
            val launchResult = launch(client.currentUser?.id)
            when (launchResult.responseCode) {
                BillingClient.BillingResponseCode.OK -> {}
                BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED ->
                    flow.deferred.complete(PurchaseOutcome.AlreadyOwned)
                else -> flow.deferred.complete(
                    PurchaseOutcome.Failed(launchResult.responseCode, launchResult.debugMessage),
                )
            }
            when (val outcome = flow.deferred.await()) {
                is PurchaseOutcome.Cancelled -> {
                    SalesLog.info(SalesLog.Category.STORE, "purchase($productId) — user cancelled")
                    PurchaseResult.UserCancelled
                }
                is PurchaseOutcome.AlreadyOwned -> {
                    // No new purchase happened. Re-upload the existing one so
                    // the backend can decide whether it still grants anything
                    // (mirrors iOS's expired/already-owned handling).
                    SalesLog.info(SalesLog.Category.STORE, "purchase($productId) — already owned, re-applying")
                    applyOwnedPurchase(productId)
                }
                is PurchaseOutcome.Failed -> throw SalesError.InvalidState(
                    "billing_error_${outcome.code}: ${outcome.message}",
                )
                is PurchaseOutcome.Purchased -> finishPurchase(productId, outcome.purchase)
            }
        } finally {
            synchronized(pendingLock) { activePurchase = null }
        }
    }

    /**
     * Upload one dialog-delivered (or already-owned) purchase and finish it
     * with Play only if the server applied it (audit B2):
     *  - applied → acknowledged / consumed → [PurchaseResult.Success];
     *  - rejected for good ([ReceiptVerdict.TERMINAL]) → left unacknowledged,
     *    so Google refunds it → [PurchaseResult.NotEntitled];
     *  - not applied yet ([ReceiptVerdict.RETRY]: a failed upload, or the
     *    server's `ok: false` for a reason a retry can fix) → left
     *    unacknowledged for the observer to re-upload → throws
     *    [SalesError.ReceiptUpload]. Play has charged the user by now, which
     *    a caller cannot tell from a pre-dialog Network/Http otherwise. Via
     *    [applyOwnedPurchase] (ITEM_ALREADY_OWNED) the purchase may already be
     *    acknowledged: nothing new was charged there — same error class, see
     *    its KDoc.
     */
    private suspend fun finishPurchase(productId: String, purchase: Purchase): PurchaseResult {
        when (purchase.purchaseState) {
            Purchase.PurchaseState.PENDING -> {
                SalesLog.info(SalesLog.Category.STORE, "purchase($productId) — pending (slow payment / approval)")
                return PurchaseResult.Pending
            }
            Purchase.PurchaseState.PURCHASED -> {}
            else -> {
                SalesLog.warn(SalesLog.Category.STORE, "purchase($productId) — UNSPECIFIED purchase state")
                return PurchaseResult.Unverified("unspecified_purchase_state")
            }
        }
        SalesLog.info(SalesLog.Category.STORE, "purchase($productId) — purchased, uploading receipt")
        // Under [processing], so the observer path never uploads the same
        // purchase at the same time (which would race on the server).
        val upload = processing.withLock {
            upload(purchase).also { if (it is Upload.Applied) finishWithPlay(purchase) }
        }
        return when (upload) {
            is Upload.Applied -> {
                SalesLog.info(SalesLog.Category.STORE, "purchase($productId) — applied ${upload.result.applied.size} receipt(s)")
                PurchaseResult.Success(upload.result.applied)
            }
            is Upload.Terminal -> {
                SalesLog.warn(SalesLog.Category.STORE, "purchase($productId) — rejected for good (${upload.reason}); left unacknowledged so Google refunds it")
                PurchaseResult.NotEntitled(upload.reason)
            }
            is Upload.Retry -> {
                SalesLog.warn(SalesLog.Category.STORE, "purchase($productId) — not applied (${upload.cause.message}); left unacknowledged for a retry")
                throw SalesError.ReceiptUpload(productId, upload.cause)
            }
        }
    }

    /** Serialises upload + finish across purchase(), the purchase listener and the sweep. */
    private val processing = Mutex()

    /** One upload's outcome, per [ReceiptVerdict]. */
    private sealed class Upload {
        class Applied(val result: ApplyResult) : Upload()
        class Terminal(val reason: String) : Upload()

        /** [cause]: the upload's own failure, or [SalesError.ReceiptNotApplied] with the server's code. */
        class Retry(val cause: SalesError) : Upload()
    }

    /** Upload [purchase]'s receipt and classify the answer. Never finishes anything with Play. */
    private suspend fun upload(purchase: Purchase): Upload {
        val resp = try {
            client.applyReceipt(receiptString(purchase))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Upload.Retry(e as? SalesError ?: SalesError.Network(e.message ?: e.javaClass.simpleName))
        }
        val first = resp.applied.firstOrNull()
        return when (ReceiptVerdict.of(first)) {
            ReceiptVerdict.APPLIED -> Upload.Applied(resp)
            ReceiptVerdict.TERMINAL -> Upload.Terminal(first?.error ?: "not_entitled")
            ReceiptVerdict.RETRY -> Upload.Retry(SalesError.ReceiptNotApplied(first?.error ?: ReceiptVerdict.NO_RECEIPT_RESULT))
        }
    }

    /** Re-apply an already-owned purchase (ITEM_ALREADY_OWNED path). */
    private suspend fun applyOwnedPurchase(productId: String): PurchaseResult {
        for (type in listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)) {
            val result = store.queryPurchases(type)
            val purchase = result.purchases.firstOrNull { productId in it.products }
            if (purchase != null) return finishPurchase(productId, purchase)
        }
        return PurchaseResult.NotEntitled("already_owned_purchase_not_found")
    }

    // ------------------------------------------------------------------
    // Observer path (out-of-band purchases)
    // ------------------------------------------------------------------

    private fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                for (purchase in purchases.orEmpty()) {
                    val awaiter = synchronized(pendingLock) {
                        val active = activePurchase
                        if (active != null && purchase.products.any { it in active.productIds }) {
                            activePurchase = null
                            active.deferred
                        } else {
                            null
                        }
                    }
                    if (awaiter != null) {
                        awaiter.complete(PurchaseOutcome.Purchased(purchase))
                    } else if (purchase.purchaseState == Purchase.PurchaseState.PURCHASED) {
                        // Out-of-band: renewal, pending purchase resolving, or a
                        // purchase from another surface. Auto-upload like the
                        // iOS Transaction.updates observer.
                        scope.launch { handleObservedPurchase(purchase) }
                    }
                }
            }
            // Non-OK responses carry no purchases; there is at most one
            // dialog in flight (purchaseMutex), so the outcome is its.
            BillingClient.BillingResponseCode.USER_CANCELED -> completeActive(PurchaseOutcome.Cancelled)
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> completeActive(PurchaseOutcome.AlreadyOwned)
            else -> completeActive(PurchaseOutcome.Failed(result.responseCode, result.debugMessage))
        }
    }

    private fun completeActive(outcome: PurchaseOutcome) {
        val awaiter = synchronized(pendingLock) {
            val active = activePurchase
            activePurchase = null
            active?.deferred
        }
        awaiter?.complete(outcome)
    }

    /**
     * Observer path for one purchase: upload → finish only what the server
     * applied. Anything else stays unacknowledged, so a redelivery (next
     * sweep or next launch) retries it — the server is idempotent on the
     * transaction id — or, for a [ReceiptVerdict.TERMINAL] rejection, Google
     * refunds it.
     */
    private suspend fun handleObservedPurchase(purchase: Purchase) {
        val applied = processing.withLock {
            when (val upload = upload(purchase)) {
                is Upload.Applied -> {
                    finishWithPlay(purchase)
                    true
                }
                is Upload.Terminal -> {
                    SalesLog.warn(SalesLog.Category.OBSERVER, "purchase ${purchase.products} rejected for good (${upload.reason}); left unacknowledged so Google refunds it")
                    false
                }
                is Upload.Retry -> {
                    SalesLog.warn(SalesLog.Category.OBSERVER, "purchase ${purchase.products} not applied (${upload.cause.message}); left unacknowledged for a retry")
                    false
                }
            }
        }
        if (applied) onObservedPurchaseApplied?.invoke()
    }

    /**
     * Tell Google the purchase was granted: consume consumables (so they
     * can be repurchased), acknowledge everything else. Only ever called for
     * a receipt the server APPLIED ([Upload.Applied]).
     */
    private suspend fun finishWithPlay(purchase: Purchase) {
        val catalog = client.configuredProducts.associateBy { it.productId }
        val isConsumable = purchase.products.any { catalog[it]?.isConsumedOnPlay == true }
        try {
            if (isConsumable) {
                store.consume(purchase.purchaseToken)
            } else if (!purchase.isAcknowledged) {
                store.acknowledge(purchase.purchaseToken)
            }
        } catch (e: Exception) {
            // Non-fatal: the sweep on next launch acknowledges it (the server
            // already recorded the receipt; re-upload is idempotent).
            SalesLog.warn(SalesLog.Category.OBSERVER, "acknowledge/consume failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // Receipts
    // ------------------------------------------------------------------

    /**
     * Pull every purchase currently owned on this device and return their
     * receipt strings (for [SalesClient.restorePurchases]). The SDK never
     * interprets receipts — these strings go to the server as-is.
     */
    suspend fun queryCurrentReceipts(): List<String> {
        store.ensureReady()
        val out = mutableListOf<String>()
        for (type in listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)) {
            val result = store.queryPurchases(type)
            if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) continue
            for (purchase in result.purchases) {
                if (purchase.purchaseState == Purchase.PurchaseState.PURCHASED) {
                    out.add(receiptString(purchase))
                }
            }
        }
        return out
    }

    /**
     * The on-the-wire receipt: a self-describing JSON envelope carrying
     * everything a server needs to validate a Play purchase (the signed
     * `originalJson` + `signature` pair AND the `purchaseToken` for a
     * Play Developer API lookup).
     */
    internal fun receiptString(purchase: Purchase): String = JSONObject().apply {
        put("platform", "google_play")
        put("packageName", purchase.packageName)
        put("productIds", JSONArray(purchase.products))
        put("purchaseToken", purchase.purchaseToken)
        purchase.orderId?.let { put("orderId", it) }
        put("purchaseTime", purchase.purchaseTime)
        put("purchaseState", purchase.purchaseState)
        put("quantity", purchase.quantity)
        put("isAutoRenewing", purchase.isAutoRenewing)
        put("originalJson", purchase.originalJson)
        put("signature", purchase.signature)
    }.toString()
}
