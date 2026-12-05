package com.salescentral.sdk

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.google.android.play.core.integrity.model.IntegrityErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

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
 *  - acknowledge/consume a purchase ONLY after the server APPLIED it —
 *    the analog of iOS finishing a transaction only after upload. An
 *    unacknowledged purchase is auto-refunded by Google after 3 days, so
 *    a purchase the backend never applied is never silently kept,
 *  - retry what did not complete while the app runs (1.4.2): an upload the
 *    server did not apply, an acknowledgement Play refused. See "Retries".
 *
 * ## Retries
 * Play's own purchase list is the durable queue: a purchase stays listed
 * until it is acknowledged, consumed or refunded. A sweep walks that list and
 * handles every purchase still unfinished — once any bootstrap succeeded (or
 * a purchase ran with a user), on every return to the foreground (Google:
 * "call queryPurchasesAsync() in your app's onResume()"), when the network
 * returns after a network failure, and on a jittered backoff timer
 * ([RETRY_BACKOFF_MS]; [SLOW_RETRY_BACKOFF_MS] for what only an operator or
 * identity change can fix) while the process lives. A
 * [PurchaseLedger] remembers per purchase what Play cannot: that the server
 * already applied it (the next attempt only acknowledges — no second upload),
 * when the next upload is due, and that it was rejected for good (never
 * uploaded again; Google refunds it). Uploads stop when Play's 3-day
 * acknowledgement window ([ACK_WINDOW_MS]) has passed; finishing a purchase
 * the server applied goes on for as long as Play lists it unfinished. Play
 * Integrity and Play calls are bounded (25 s / 20 s). The server is
 * idempotent on the transaction id, so a retry cannot grant twice.
 *
 * Owned by [SalesCentral]; you don't normally construct this directly.
 */
class PlayBillingConnector internal constructor(
    private val store: PlayStore,
    private val client: SalesClient,
    /** Called after an observed (out-of-band) purchase was applied server-side. */
    internal var onObservedPurchaseApplied: (suspend () -> Unit)? = null,
    /** Where the observer path, sweeps and retry timers run. The tests hand in one on their scheduler. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val ledger: PurchaseLedger = InMemoryPurchaseLedger(),
    /** Wall clock for the ledger (the tests' virtual time). */
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Watches for the network coming back while a retry waits for it; null = never watch. */
    private val reconnectMonitorFactory: (() -> ReconnectMonitor)? = null,
    /** The jitter draw in [0, 1) (see [jittered]); the tests pass 0.5 — no jitter. */
    private val random: () -> Double = { Random.nextDouble() },
) {

    constructor(
        context: Context,
        client: SalesClient,
        onObservedPurchaseApplied: (suspend () -> Unit)? = null,
    ) : this(
        store = BillingClientPlayStore(context),
        client = client,
        onObservedPurchaseApplied = onObservedPurchaseApplied,
        ledger = SharedPrefsPurchaseLedger(context),
        reconnectMonitorFactory = { NetworkMonitor(context.applicationContext) },
    )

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

    /** Set by [startObserving] (after bootstrap: uploads need a user). Sweeps and timers run only then. */
    @Volatile
    private var observing = false

    @Volatile
    private var shutDown = false

    // ------------------------------------------------------------------
    // Observing + the sweep
    // ------------------------------------------------------------------

    /**
     * Start observing out-of-band purchases: connect and sweep every purchase
     * Play still lists as unfinished (the analog of `Transaction.updates`
     * redelivering unfinished transactions on launch), then keep sweeping on
     * [onForeground], on reconnect and on the retry timer. Idempotent.
     */
    fun startObserving() {
        if (observing || shutDown) return
        observing = true
        requestSweep("launch")
    }

    /**
     * A user exists, so uploads can work: make sure the retry machinery runs
     * (fix round 1, I-2) — also when no bootstrap through the store succeeded
     * (the user came from a bare `ensureUser`, a paywall refresh).
     */
    private fun startObservingIfSignedIn() {
        if (!observing && client.currentUser != null) startObserving()
    }

    /**
     * The app came back to the foreground: sweep again, for purchases that
     * completed while it was away (a pending payment approved, a purchase on
     * another surface) and for retries that are due. Wired by [SalesCentral]
     * to the session tracker's foreground event. A no-op before
     * [startObserving].
     */
    internal fun onForeground() {
        requestSweep("foreground")
    }

    /**
     * Called with Play's country when it answers AFTER [playCountry] stopped
     * waiting (or did not wait: a country was remembered) and differs from the
     * one [playCountry] answered: the user context the bootstrap sent lacked it.
     */
    @Volatile
    internal var onPlayCountry: ((String) -> Unit)? = null

    @Volatile
    private var playCountryAnswer: String? = null
    private val playCountryLock = Any()

    // Guarded by playCountryLock.
    private var playCountryLookup: Deferred<String?>? = null
    private var playCountryWaitOver = false
    /** What [playCountry] answered when it stopped waiting (the remembered country, or null). */
    private var playCountryGiven: String? = null

    /**
     * The country of the user's Play account, upper-case ISO alpha-2, for the
     * bootstrap's user context. With nothing remembered, Play's answer, waiting
     * at most [waitMs] for it. With a country remembered — the last one Play
     * gave this device ([SalesClient.deviceLocal]) — that one at once, without
     * waiting (1.9.0, a first launch is the only one that waits). Never throws.
     *
     * The answer is in [SalesClient.playCountry] when this returns, written
     * here, and the remembered country only while Play has not answered, so it
     * never overwrites a fresh answer. Play's answer is written to the device
     * and to [SalesClient.playCountry]; an answer after the wait still lands
     * (the lookup is not cancelled) and calls [onPlayCountry] when it differs
     * from what this returned, so a slow Play or a changed account still
     * corrects the context.
     */
    internal suspend fun playCountry(waitMs: Long): String? {
        playCountryAnswer?.let { return it }
        val remembered = rememberedPlayCountry()
        val lookup = synchronized(playCountryLock) {
            // A caller is waiting again (start() retried after an offline launch): an answer now is in time.
            playCountryWaitOver = false
            playCountryLookup ?: scope.async { lookUpPlayCountry() }.also { playCountryLookup = it }
        }
        if (remembered == null) {
            val fresh = try {
                withTimeoutOrNull(waitMs) { lookup.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (fresh != null) return fresh
        }
        // Stop waiting — unless Play answered meanwhile: its answer wins and is already in the client.
        return synchronized(playCountryLock) {
            playCountryAnswer ?: run {
                playCountryWaitOver = true
                playCountryGiven = remembered
                if (remembered != null) client.playCountry = remembered
                remembered
            }
        }
    }

    private fun rememberedPlayCountry(): String? =
        isoCountry(client.deviceLocal.getString(DL_PLAY_COUNTRY))

    private suspend fun lookUpPlayCountry(): String? {
        try {
            store.ensureReady()
            val answer = store.queryBillingCountry()
            val code = isoCountry(answer.countryCode)
            if (answer.billingResult.responseCode != BillingClient.BillingResponseCode.OK || code == null) {
                SalesLog.info(SalesLog.Category.OBSERVER, "Play gave no billing country (${answer.billingResult.responseCode})")
                synchronized(playCountryLock) { playCountryLookup = null }
                return null
            }
            client.deviceLocal.put(mapOf(DL_PLAY_COUNTRY to code))
            val late = synchronized(playCountryLock) {
                client.playCountry = code
                playCountryAnswer = code
                playCountryWaitOver && code != playCountryGiven
            }
            if (late) onPlayCountry?.invoke(code)
            return code
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SalesLog.info(SalesLog.Category.OBSERVER, "Play billing country lookup failed")
            synchronized(playCountryLock) { playCountryLookup = null }
            return null
        }
    }

    /** Stop sweeping, cancel timers and release the Play connection ([SalesCentral.reset]). */
    internal fun shutdown() {
        shutDown = true
        observing = false
        stopReconnectMonitor()
        scope.coroutineContext.cancelChildren()
        store.shutdown()
    }

    private val sweepRequested = AtomicBoolean(false)
    private val sweepRunning = AtomicBoolean(false)

    /**
     * Ask for a sweep. Coalesced: one sweep runs at a time, and requests that
     * arrive while it runs collapse into one more pass after it.
     */
    private fun requestSweep(reason: String) {
        if (!observing || shutDown) return
        sweepRequested.set(true)
        if (!sweepRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (sweepRequested.getAndSet(false)) {
                    try {
                        sweep(reason)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        SalesLog.warn(SalesLog.Category.OBSERVER, "sweep ($reason) failed: ${e.message}")
                    }
                }
            } finally {
                sweepRunning.set(false)
            }
            // A request that landed after the loop's last check would otherwise be stranded.
            if (sweepRequested.get()) requestSweep(reason)
        }
    }

    /**
     * Consecutive sweeps that could not reach Play or list all of its
     * purchases. Sets [notBeforeMs]: until then the timer does not sweep
     * again, however due a record is — a record whose purchase Play could not
     * list stays due, and re-sweeping at once would spin.
     */
    private var sweepFailures = 0

    @Volatile
    private var notBeforeMs = 0L

    /** Walk Play's purchase list and handle every purchase still unfinished. */
    private suspend fun sweep(reason: String) {
        if (client.analyticsOnly) return
        try {
            store.ensureReady()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SalesLog.warn(SalesLog.Category.OBSERVER, "sweep ($reason): Play unreachable (${e.message}); retrying later")
            sweepFailed()
            return
        }
        val startedAt = nowMs()
        prune(startedAt)
        val listed = mutableSetOf<String>()
        var complete = true
        for (type in listOf(BillingClient.ProductType.INAPP, BillingClient.ProductType.SUBS)) {
            val result = try {
                queryPurchasesBounded(type)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (result == null || result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                complete = false
                SalesLog.warn(SalesLog.Category.OBSERVER, "sweep ($reason): $type query failed (${result?.billingResult?.responseCode})")
                continue
            }
            for (purchase in result.purchases) {
                if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) continue
                val key = PurchaseLedger.key(purchase.purchaseToken)
                listed += key
                processListed(purchase, key)
            }
        }
        if (!complete) {
            sweepFailed()
            return
        }
        // A record whose purchase Play no longer lists (refunded, consumed
        // elsewhere) has nothing left to do. Records made during this sweep
        // (purchase() can run alongside it) are kept.
        processing.withLock {
            for ((key, record) in ledger.all()) {
                if (record.isPending && key !in listed && record.firstSeenAtMs < startedAt) ledger.remove(key)
            }
        }
        sweepFailures = 0
        notBeforeMs = 0
        reschedule()
    }

    /**
     * Play could not be reached or could not list everything: sweep again
     * after the backoff — not before, however due a record is — even with no
     * record pending (Play's list may hold purchases the ledger never saw).
     */
    private fun sweepFailed() {
        sweepFailures++
        notBeforeMs = nowMs() + retryDelayMs(sweepFailures)
        reschedule()
        scheduleTimer(notBeforeMs)
    }

    /**
     * One purchase Play lists as PURCHASED: finish, upload or skip it.
     *
     * Play's own state decides first (fix round 1, M-2) — finishing goes on
     * for as long as Play lists a purchase unfinished, whatever the local
     * record says, because a record can be wrong (a stale ITEM_NOT_OWNED
     * marked it finished; its window passed while only Play was left to tell):
     *  - acknowledged consumable: only the server's acknowledge backstop
     *    acknowledges one, and only after applying it — consume it, no upload;
     *  - acknowledged pass (`non_renewing_subscription`): consume it only when
     *    the ledger says this SDK applied it (M-7: a pass SDK ≤ 1.4.1
     *    acknowledged has no record and is left alone — consuming it would make
     *    it unrestorable, and re-uploading it could grant it again);
     *  - anything else acknowledged: done;
     *  - unacknowledged and applied (record APPLIED or FINISHED): finish only,
     *    every sweep, no window — it costs no server call and no Play
     *    Integrity token, and giving up would let Google refund an applied sale;
     *  - unacknowledged, not applied: upload, within the backoff and Play's
     *    3-day window; rejected for good or past the window: left for Google
     *    to refund.
     */
    private suspend fun processListed(purchase: Purchase, key: String) {
        var applied = false
        processing.withLock {
            val now = nowMs()
            val record = ledger.get(key)
            val terminal = record?.isRejectedForGood == true
            val appliedBefore = record?.state == PurchaseRecord.State.APPLIED ||
                record?.state == PurchaseRecord.State.FINISHED
            if (purchase.isAcknowledged) {
                val consumeNow = when (productTypeOf(purchase)) {
                    SalesProduct.TYPE_CONSUMABLE -> !terminal
                    SalesProduct.TYPE_NON_RENEWING_SUBSCRIPTION -> appliedBefore
                    else -> false
                }
                if (!consumeNow) {
                    // Finished (or, for an older SDK's pass, left as it was): nothing to do.
                    record?.takeIf { it.isPending }?.let { ledger.remove(key) }
                    return@withLock
                }
                finishAndRecord(purchase, key, (record ?: newRecord(purchase, now)).copy(state = PurchaseRecord.State.APPLIED))
                // Applied without this device's upload (the server's notification
                // path): the user's balance here is stale until refreshed.
                applied = !appliedBefore
                return@withLock
            }
            val current = record ?: newRecord(purchase, now).also { ledger.put(key, it) }
            when (current.state) {
                PurchaseRecord.State.GIVEN_UP -> return@withLock
                PurchaseRecord.State.APPLIED, PurchaseRecord.State.FINISHED ->
                    // Only Play is left to tell — every sweep tries, backoff or not.
                    finishAndRecord(purchase, key, current.copy(state = PurchaseRecord.State.APPLIED))
                PurchaseRecord.State.NOT_APPLIED -> {
                    if (windowPassed(current, now)) return@withLock giveUp(key, current, ACK_WINDOW_PASSED)
                    if (current.retryAtMs > now) return@withLock
                    applied = uploadAndRecord(purchase, key, current) is Upload.Applied
                }
            }
        }
        if (applied) onObservedPurchaseApplied?.invoke()
    }

    private fun newRecord(purchase: Purchase, now: Long) =
        PurchaseRecord(productIdOf(purchase), PurchaseRecord.State.NOT_APPLIED, firstSeenAtMs = now)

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
            val result = withPlayTimeout { store.queryProductDetails(type, productIds) }
                ?: ProductQueryResult(timedOut(), emptyList(), emptyMap())
            if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                throw SalesError.Network(
                    "Play product query failed: ${result.billingResult.debugMessage} " +
                        "(${result.billingResult.responseCode})",
                    billingResponseCode = result.billingResult.responseCode,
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
     * before Play charged anything (connection, product/offer lookup, a
     * non-OK dialog launch) — and [SalesError.InvalidState] also when Play's
     * listener reports a failure (`billing_error_<code>`), which can, rarely,
     * follow a charge Play then completes (an ERROR / NETWORK_ERROR, an OK
     * with no purchase): the sweep finds and applies such a purchase.
     * Throws [SalesError.ReceiptUpload] when Play completed the purchase but
     * the server has not applied it — the user is charged; see that error's
     * doc for how the SDK retries it.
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
     * launch result. Internal so the JVM tests can drive the flow without a
     * `ProductDetails` or an `Activity`.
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
     *  - applied → acknowledged / consumed → [PurchaseResult.Success] (when
     *    Play refuses the acknowledgement, the purchase is still applied and
     *    the retry loop acknowledges it later);
     *  - rejected for good ([ReceiptVerdict.TERMINAL]) → left unacknowledged,
     *    so Google refunds it → [PurchaseResult.NotEntitled];
     *  - not applied yet ([ReceiptVerdict.RETRY]: a failed upload, or the
     *    server's `ok: false` for a reason a retry can fix) → left
     *    unacknowledged for the retry loop → throws [SalesError.ReceiptUpload].
     *    Play has charged the user by now, which a caller cannot tell from a
     *    pre-dialog Network/Http otherwise. Via [applyOwnedPurchase]
     *    (ITEM_ALREADY_OWNED) the purchase may already be acknowledged:
     *    nothing new was charged there — same error class, see its KDoc.
     *
     * User-initiated, so it uploads now whatever the backoff says. Two cases
     * are answered from the ledger without an upload: a purchase already
     * rejected for good, and one the server already applied (fix round 1,
     * I-1) — that one only needs finishing with Play, which no server or Play
     * Integrity outage can block, and a failed re-upload must never turn an
     * applied sale back into "not applied".
     *
     * [alreadyOwned]: reached through [applyOwnedPurchase] (Play answered
     * ITEM_ALREADY_OWNED, so this call charged nothing) — then a Success the
     * server had already applied before reports
     * [PurchaseResult.Success.alreadyApplied].
     */
    private suspend fun finishPurchase(productId: String, purchase: Purchase, alreadyOwned: Boolean = false): PurchaseResult {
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
        val key = PurchaseLedger.key(purchase.purchaseToken)
        // Under [processing], so the sweep / observer never upload the same
        // purchase at the same time (which would race on the server).
        val upload = processing.withLock {
            val record = ledger.get(key)
                ?: PurchaseRecord(productId, PurchaseRecord.State.NOT_APPLIED, firstSeenAtMs = nowMs())
            val decided = record.lastError
            when {
                record.isRejectedForGood && decided != null ->
                    Upload.Terminal(decided)
                record.state == PurchaseRecord.State.APPLIED || record.state == PurchaseRecord.State.FINISHED -> {
                    // The server applied it already: only Play is left to tell.
                    finishAndRecord(purchase, key, record.copy(state = PurchaseRecord.State.APPLIED))
                    Upload.AppliedEarlier
                }
                else -> uploadAndRecord(purchase, key, record)
            }
        }
        startObservingIfSignedIn()
        reschedule()
        return when (upload) {
            is Upload.Applied -> {
                SalesLog.info(SalesLog.Category.STORE, "purchase($productId) — applied ${upload.result.applied.size} receipt(s)")
                val serverHadIt = upload.result.applied.firstOrNull()?.alreadyProcessed == true
                PurchaseResult.Success(upload.result.applied, alreadyApplied = alreadyOwned && serverHadIt)
            }
            is Upload.AppliedEarlier -> {
                SalesLog.info(SalesLog.Category.STORE, "purchase($productId) — applied earlier; finished with Play, no upload")
                PurchaseResult.Success(
                    listOf(
                        AppliedReceipt(
                            ok = true,
                            transactionId = purchase.orderId,
                            originalTransactionId = purchase.purchaseToken,
                            productId = productId,
                            alreadyProcessed = true,
                        ),
                    ),
                    alreadyApplied = alreadyOwned,
                )
            }
            is Upload.Terminal -> {
                SalesLog.warn(SalesLog.Category.STORE, "purchase($productId) — rejected for good (${upload.reason}); left unacknowledged so Google refunds it")
                PurchaseResult.NotEntitled(upload.reason)
            }
            is Upload.Retry -> {
                SalesLog.warn(SalesLog.Category.STORE, "purchase($productId) — not applied (${upload.cause.message}); left unacknowledged, the SDK retries it")
                throw SalesError.ReceiptUpload(productId, upload.cause)
            }
        }
    }

    /**
     * Re-apply an already-owned purchase (ITEM_ALREADY_OWNED path): find it in
     * Play's list and upload it. A query Play fails is reported as such
     * ([SalesError.Network]) rather than as "not found".
     */
    private suspend fun applyOwnedPurchase(productId: String): PurchaseResult {
        val catalogType = client.configuredProducts.firstOrNull { it.productId == productId }?.playProductType
        val types = if (catalogType == BillingClient.ProductType.INAPP) {
            listOf(BillingClient.ProductType.INAPP, BillingClient.ProductType.SUBS)
        } else {
            listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)
        }
        for (type in types) {
            val result = queryPurchasesBounded(type)
            if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                throw SalesError.Network(
                    "Play purchase query failed: ${result.billingResult.debugMessage} (${result.billingResult.responseCode})",
                    billingResponseCode = result.billingResult.responseCode,
                )
            }
            val purchase = result.purchases.firstOrNull { productId in it.products }
            if (purchase != null) return finishPurchase(productId, purchase, alreadyOwned = true)
        }
        return PurchaseResult.NotEntitled("already_owned_purchase_not_found")
    }

    // ------------------------------------------------------------------
    // Observer path (out-of-band purchases)
    // ------------------------------------------------------------------

    private fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                if (purchases.isNullOrEmpty()) {
                    // OK without a purchase answers nothing; leaving an open
                    // sheet's purchase() waiting would hold purchaseMutex — and
                    // every later purchase — forever. A purchase Play does
                    // complete after all still reaches the observer path / sweep.
                    completeActive(PurchaseOutcome.Failed(result.responseCode, "Play reported OK without a purchase"))
                    return
                }
                for (purchase in purchases) {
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
                        // Out-of-band: a pending purchase resolving, or a purchase
                        // from another surface. Auto-upload like the iOS
                        // Transaction.updates observer.
                        scope.launch {
                            try {
                                processListed(purchase, PurchaseLedger.key(purchase.purchaseToken))
                                reschedule()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                SalesLog.warn(SalesLog.Category.OBSERVER, "purchase update failed: ${e.message}")
                            }
                        }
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

    // ------------------------------------------------------------------
    // Upload, finish, record
    // ------------------------------------------------------------------

    /** Serialises upload + finish + ledger writes across purchase(), the listener and the sweep. */
    private val processing = Mutex()

    /** [call] bounded by [PLAY_CALL_TIMEOUT_MS]; null when Play did not answer in time. */
    private suspend fun <T> withPlayTimeout(call: suspend () -> T): T? = withTimeoutOrNull(PLAY_CALL_TIMEOUT_MS) { call() }

    /** A purchase query bounded by [PLAY_CALL_TIMEOUT_MS]; a timeout reads as SERVICE_TIMEOUT. */
    private suspend fun queryPurchasesBounded(type: String): PurchasesQueryResult =
        withPlayTimeout { store.queryPurchases(type) } ?: PurchasesQueryResult(timedOut(), emptyList())

    @Suppress("DEPRECATION")
    private fun timedOut(): BillingResult = BillingResult.newBuilder()
        .setResponseCode(BillingClient.BillingResponseCode.SERVICE_TIMEOUT)
        .setDebugMessage("Play did not answer within ${PLAY_CALL_TIMEOUT_MS / 1000} s")
        .build()

    /** One upload's outcome, per [ReceiptVerdict]. */
    private sealed class Upload {
        class Applied(val result: ApplyResult) : Upload()

        /** No upload: the ledger says the server applied it before (finished with Play now). */
        object AppliedEarlier : Upload()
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

    /**
     * Upload, then record the outcome — and finish with Play when applied.
     * Must be called under [processing].
     */
    private suspend fun uploadAndRecord(purchase: Purchase, key: String, record: PurchaseRecord): Upload {
        val upload = upload(purchase)
        val now = nowMs()
        when (upload) {
            is Upload.Applied -> {
                val applied = record.copy(
                    state = PurchaseRecord.State.APPLIED,
                    failures = 0,
                    retryAtMs = 0,
                    lastError = null,
                    waitsForNetwork = false,
                )
                ledger.put(key, applied)
                val acknowledgedByServer = upload.result.applied.firstOrNull()?.acknowledged == true
                finishAndRecord(purchase, key, applied, acknowledgedByServer)
            }
            is Upload.AppliedEarlier -> {}
            is Upload.Terminal -> giveUp(key, record, upload.reason, rejectedForGood = true)
            is Upload.Retry -> {
                val failures = record.failures + 1
                val wait = retryDelayMs(failures, slow = upload.cause.code in OPERATOR_FIX_CODES)
                ledger.put(
                    key,
                    record.copy(
                        // Never downgrade: a record the server applied stays applied.
                        state = if (record.state == PurchaseRecord.State.APPLIED) PurchaseRecord.State.APPLIED else PurchaseRecord.State.NOT_APPLIED,
                        failures = failures,
                        retryAtMs = now + wait,
                        lastError = upload.cause.code ?: upload.cause.javaClass.simpleName,
                        waitsForNetwork = upload.cause.isNetworkFailure(),
                    ),
                )
                SalesLog.warn(SalesLog.Category.OBSERVER, "purchase ${record.productId} not applied (${upload.cause.message}); retry #$failures in ${wait / 1000}s")
            }
        }
        return upload
    }

    /**
     * Acknowledge / consume [purchase] (the server applied it) and record the
     * outcome. [acknowledgedByServer]: the server's upload answer said it
     * acknowledged the purchase itself. Under [processing].
     */
    private suspend fun finishAndRecord(
        purchase: Purchase,
        key: String,
        record: PurchaseRecord,
        acknowledgedByServer: Boolean = false,
    ) {
        when (val finished = finishWithPlay(purchase, acknowledgedByServer)) {
            is Finish.Done -> ledger.put(key, record.copy(state = PurchaseRecord.State.FINISHED, lastError = null, waitsForNetwork = false))
            is Finish.Failed -> {
                val failures = record.failures + 1
                ledger.put(
                    key,
                    record.copy(
                        state = PurchaseRecord.State.APPLIED,
                        failures = failures,
                        retryAtMs = nowMs() + retryDelayMs(failures),
                        lastError = "billing_${finished.code}",
                        waitsForNetwork = finished.code == BillingClient.BillingResponseCode.NETWORK_ERROR ||
                            finished.code == BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                    ),
                )
                SalesLog.warn(SalesLog.Category.OBSERVER, "purchase ${record.productId} applied, but Play refused to finish it (${finished.code} ${finished.message}); retrying")
            }
        }
    }

    private fun giveUp(key: String, record: PurchaseRecord, reason: String, rejectedForGood: Boolean = false) {
        ledger.put(
            key,
            record.copy(
                state = PurchaseRecord.State.GIVEN_UP,
                lastError = reason,
                retryAtMs = 0,
                waitsForNetwork = false,
                // 1.6.3: remembered as such, whatever the code (`retryable: false`).
                terminal = rejectedForGood,
            ),
        )
        SalesLog.warn(
            SalesLog.Category.OBSERVER,
            "purchase ${record.productId} given up ($reason) — left unacknowledged; Google refunds it",
        )
    }

    private sealed class Finish {
        object Done : Finish()
        class Failed(val code: Int, val message: String) : Finish()
    }

    /**
     * Tell Google the purchase was granted: consume consumables and passes
     * (so they can be repurchased), acknowledge everything else — and check
     * Play's answer (1.4.2; it used to be dropped). A transient refusal is
     * retried in the call (Google: simple retries for an in-session action,
     * developer.android.com/google/play/billing/errors); ITEM_NOT_OWNED means
     * nothing is left to finish (consumed, refunded or revoked). Only ever
     * called for a receipt the server APPLIED ([Upload.Applied]).
     *
     * Nothing to acknowledge when Play's copy says it is acknowledged, or the
     * server said it acknowledged it ([acknowledgedByServer] — the server's
     * acknowledge backstop, whose acknowledgement the device's purchase
     * object predates). A consumable is consumed either way: acknowledged is
     * not consumed, and only a consumed pack can be bought again.
     */
    private suspend fun finishWithPlay(purchase: Purchase, acknowledgedByServer: Boolean = false): Finish {
        val consume = isConsumedOnPlay(purchase)
        if (!consume && (purchase.isAcknowledged || acknowledgedByServer)) return Finish.Done
        var attempt = 0
        while (true) {
            val answer = try {
                withPlayTimeout {
                    if (consume) store.consume(purchase.purchaseToken) else store.acknowledge(purchase.purchaseToken)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BillingResult.newBuilder()
                    .setResponseCode(BillingClient.BillingResponseCode.ERROR)
                    .setDebugMessage(e.message ?: e.javaClass.simpleName)
                    .build()
            }
            // A call Play never answered is not retried here (another 20 s
            // each); the retry loop tries again later.
            val result = answer ?: return timedOut().let { Finish.Failed(it.responseCode, it.debugMessage) }
            when (result.responseCode) {
                BillingClient.BillingResponseCode.OK -> return Finish.Done
                BillingClient.BillingResponseCode.ITEM_NOT_OWNED -> {
                    SalesLog.info(SalesLog.Category.OBSERVER, "purchase ${purchase.products}: Play no longer has it to finish (ITEM_NOT_OWNED)")
                    return Finish.Done
                }
                in RETRIABLE_FINISH_CODES -> if (attempt < FINISH_RETRY_DELAYS_MS.size) {
                    delay(FINISH_RETRY_DELAYS_MS[attempt++])
                } else {
                    return Finish.Failed(result.responseCode, result.debugMessage)
                }
                else -> return Finish.Failed(result.responseCode, result.debugMessage)
            }
        }
    }

    /** Consumables and passes are consumed — and so stay unfinished until consumed, even once acknowledged. */
    private fun isConsumedOnPlay(purchase: Purchase): Boolean {
        val catalog = client.configuredProducts.associateBy { it.productId }
        return purchase.products.any { catalog[it]?.isConsumedOnPlay == true }
    }

    /** The admin's product type for [purchase] (from the catalog), or null when unknown. */
    private fun productTypeOf(purchase: Purchase): String? {
        val catalog = client.configuredProducts.associateBy { it.productId }
        return purchase.products.firstNotNullOfOrNull { catalog[it]?.type }
    }

    private fun productIdOf(purchase: Purchase): String = purchase.products.firstOrNull() ?: ""

    /** The next wait after [failures] in a row: the schedule's step, jittered. */
    private fun retryDelayMs(failures: Int, slow: Boolean = false): Long =
        jittered(if (slow) slowBackoffMs(failures) else backoffMs(failures), random())

    private fun windowPassed(record: PurchaseRecord, now: Long): Boolean =
        now >= record.firstSeenAtMs + ACK_WINDOW_MS

    /** Drop records old enough that Play has long refunded or settled their purchase. */
    private suspend fun prune(now: Long) {
        processing.withLock {
            for ((key, record) in ledger.all()) {
                if (now - record.firstSeenAtMs > ACK_WINDOW_MS + PRUNE_GRACE_MS) ledger.remove(key)
            }
        }
    }

    // ------------------------------------------------------------------
    // Timer + reconnect monitor
    // ------------------------------------------------------------------

    private val timerLock = Any()
    private var timerJob: Job? = null
    private var timerAtMs: Long = Long.MAX_VALUE

    /**
     * Point the retry timer at the earliest due record (its backoff, capped at
     * its window end so the give-up happens on time; never before
     * [notBeforeMs]) and watch the network while a record waits for it.
     */
    private fun reschedule() {
        if (!observing || shutDown) return
        val pending = ledger.all().values.filter { it.isPending }
        val next = pending.minOfOrNull {
            // A not-applied record gives up at its window end, on time; an
            // applied one never gives up (M-2), so its window caps nothing.
            if (it.state == PurchaseRecord.State.NOT_APPLIED) minOf(it.retryAtMs, it.firstSeenAtMs + ACK_WINDOW_MS) else it.retryAtMs
        }?.let { maxOf(it, notBeforeMs) }
        synchronized(timerLock) {
            timerJob?.cancel()
            timerJob = null
            timerAtMs = Long.MAX_VALUE
        }
        if (next != null) scheduleTimer(next)
        if (pending.any { it.waitsForNetwork }) startReconnectMonitor() else stopReconnectMonitor()
    }

    /** Sweep at [atMs] (earlier than any timer already set wins). */
    private fun scheduleTimer(atMs: Long) {
        if (!observing || shutDown) return
        synchronized(timerLock) {
            if (timerJob?.isActive == true && timerAtMs <= atMs) return
            timerJob?.cancel()
            timerAtMs = atMs
            timerJob = scope.launch {
                delay(maxOf(0L, atMs - nowMs()))
                synchronized(timerLock) { timerAtMs = Long.MAX_VALUE }
                requestSweep("timer")
            }
        }
    }

    private val monitorLock = Any()
    private var reconnectMonitor: ReconnectMonitor? = null

    private fun startReconnectMonitor() {
        val factory = reconnectMonitorFactory ?: return
        val monitor = synchronized(monitorLock) {
            if (reconnectMonitor != null || shutDown) return
            factory().also { reconnectMonitor = it }
        }
        monitor.onReconnect = { onReconnect() }
        monitor.start()
    }

    private fun stopReconnectMonitor() {
        val monitor = synchronized(monitorLock) { reconnectMonitor.also { reconnectMonitor = null } } ?: return
        monitor.stop()
    }

    /** The network is back: what failed on the network is due now, backoff or not. */
    private fun onReconnect() {
        if (!observing || shutDown) return
        scope.launch {
            processing.withLock {
                for ((key, record) in ledger.all()) {
                    if (record.isPending && record.waitsForNetwork) ledger.put(key, record.copy(retryAtMs = 0))
                }
            }
            requestSweep("reconnect")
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
            val result = queryPurchasesBounded(type)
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

    internal companion object {
        /** [SalesClient.deviceLocal] key: the last Play account country Play gave this device. */
        const val DL_PLAY_COUNTRY = "play_country"

        /**
         * Google refunds and revokes a purchase nobody acknowledged within
         * three days of it becoming PURCHASED
         * (developer.android.com/google/play/billing/integrate, "Notify Google
         * the purchase was processed"). Retries stop there.
         */
        const val ACK_WINDOW_MS: Long = 3L * 24 * 60 * 60 * 1000

        /** Records live a day past the window, then are pruned. */
        const val PRUNE_GRACE_MS: Long = 24L * 60 * 60 * 1000

        /** The record's reason once the window has passed. */
        const val ACK_WINDOW_PASSED = "acknowledgement_window_passed"

        /**
         * Waits between attempts on one purchase: after the 1st failure 30 s,
         * then 2 min, 10 min, 30 min, 1 h, then every 2 h, each spread ±20%
         * ([jittered]). Every upload is an asserted call — one Play Integrity
         * token — so a purchase the server keeps refusing costs at most ~40
         * over the 3-day window, and only while the app runs; a code only an
         * operator or identity change can fix takes [SLOW_RETRY_BACKOFF_MS]
         * (~11). A network failure skips the wait when the network returns.
         */
        val RETRY_BACKOFF_MS: LongArray = longArrayOf(
            30_000, 120_000, 600_000, 1_800_000, 3_600_000, 7_200_000,
        )

        fun backoffMs(failures: Int): Long =
            RETRY_BACKOFF_MS[(failures - 1).coerceIn(0, RETRY_BACKOFF_MS.size - 1)]

        /**
         * Waits for a rejection only an operator or a new identity can fix
         * ([OPERATOR_FIX_CODES]) — 10 min, 1 h, 4 h, then every 8 h: about 11
         * uploads (Play Integrity tokens) over the 3-day window instead of ~40
         * (fix round 1, M-3).
         */
        val SLOW_RETRY_BACKOFF_MS: LongArray = longArrayOf(600_000, 3_600_000, 14_400_000, 28_800_000)

        /**
         * The server's codes that no retry alone can fix: the operator must
         * register the product or correct the package name, or the right
         * identity must upload it (the sandbox / ownership boundary, a
         * transaction recorded on another account).
         */
        val OPERATOR_FIX_CODES: Set<String> = setOf(
            "product_not_registered",
            "package_name_mismatch",
            "ownership_boundary",
            "production_receipt_on_sandbox_user",
            "transaction_owner_mismatch",
        )

        fun slowBackoffMs(failures: Int): Long =
            SLOW_RETRY_BACKOFF_MS[(failures - 1).coerceIn(0, SLOW_RETRY_BACKOFF_MS.size - 1)]

        /**
         * [delayMs] spread by ±20% — [r] is a draw in [0, 1), 0.5 leaves it as
         * is — so devices that failed together (an outage, a quota) do not all
         * retry in the same second.
         */
        fun jittered(delayMs: Long, r: Double): Long = (delayMs * (0.8 + 0.4 * r)).toLong()

        /**
         * How long one Play acknowledge / consume / purchase or product query
         * may take (fix round 1, I-3). A call Play never answers used to hold
         * [processing] — and so every purchase's finish, which holds
         * purchaseMutex — for the life of the process. A timed-out call is
         * not retried in the call; the retry loop tries again later.
         */
        const val PLAY_CALL_TIMEOUT_MS: Long = 20_000

        /** In-call retries of a refused acknowledge / consume (3 attempts in all). */
        val FINISH_RETRY_DELAYS_MS: LongArray = longArrayOf(500, 2_000)

        /** Play's transient answers (developer.android.com/google/play/billing/errors, "Retriable BillingResult responses"). */
        @Suppress("DEPRECATION")
        val RETRIABLE_FINISH_CODES: Set<Int> = setOf(
            BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
            BillingClient.BillingResponseCode.SERVICE_TIMEOUT,
            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
            BillingClient.BillingResponseCode.ERROR,
            BillingClient.BillingResponseCode.NETWORK_ERROR,
        )
    }
}

/**
 * A transport failure (offline, DNS, TLS), or Play Integrity's own
 * NETWORK_ERROR — worth retrying the moment the network returns. Not a Play
 * Integrity quota or device problem, which a reconnect does not fix.
 */
private fun SalesError.isNetworkFailure(): Boolean =
    this is SalesError.Network && (integrityErrorCode == null || integrityErrorCode == IntegrityErrorCode.NETWORK_ERROR)
