package com.salescentral.sdk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant

/**
 * Optional convenience wrapper for observable UI (Jetpack Compose / Flows).
 *
 * [SalesStore] mirrors the [SalesClient] state into [StateFlow]s so UI can
 * react to premium / credits / subscription changes without manually
 * awaiting. In Compose: `val user by store.user.collectAsState()`.
 *
 * You don't have to use it — [SalesClient] is fully usable on its own.
 */
class SalesStore(val client: SalesClient) {

    constructor(config: SalesConfig) : this(SalesClient(config))

    private val _user = MutableStateFlow<SalesUser?>(null)
    val user: StateFlow<SalesUser?> = _user.asStateFlow()

    private val _subscription = MutableStateFlow<CurrentSubscriptionResponse?>(null)
    val subscription: StateFlow<CurrentSubscriptionResponse?> = _subscription.asStateFlow()

    /**
     * Retention-reward claim status — drive a "Claim daily reward" badge
     * off `retention.value?.available`. Refreshed by bootstrap / restore / claim.
     */
    private val _retention = MutableStateFlow<RetentionStatus?>(null)
    val retention: StateFlow<RetentionStatus?> = _retention.asStateFlow()

    /**
     * Registered catalog with effects, mirrored from the client after
     * ensureUser / restore. Drive paywall "what you get" UI off this.
     */
    private val _products = MutableStateFlow<List<SalesProduct>>(emptyList())
    val products: StateFlow<List<SalesProduct>> = _products.asStateFlow()

    /** The web products this user is offered — the [SalesClient]'s own flow. */
    val webCheckout: StateFlow<WebCheckout?> get() = client.webCheckout

    private val _lastError = MutableStateFlow<SalesError?>(null)
    val lastError: StateFlow<SalesError?> = _lastError.asStateFlow()

    internal val sessionTracker = SessionTracker(client)

    /**
     * Also run on every return to the foreground, ahead of the subscription
     * re-sync (only once [bootstrap] wired the foreground event, and never in
     * analytics-only mode). [SalesCentral] points it at the Play purchase
     * sweep, which picks up purchases that completed while the app was away
     * and retries the ones still unfinished (1.4.2). Must not block: the
     * sweep runs on its own coroutine.
     */
    internal var foregroundHook: (() -> Unit)? = null

    /**
     * Run after every successful [bootstrap] that is not analytics-only — the
     * SDK's own `start()` one and an app's later `store.bootstrap()` refresh
     * alike. [SalesCentral] points it at the Play purchase observer (fix round
     * 1, I-2): if `start()`'s bootstrap failed, the retry machinery still comes
     * up on the next bootstrap that succeeds. Idempotent on the observer side.
     */
    internal var onBootstrapped: (() -> Unit)? = null

    /**
     * True once a user has actually been established (a successful bootstrap).
     * Stays false after an offline failure so [ensureBootstrapped] retries.
     */
    @Volatile
    var didBootstrap: Boolean = false
        private set

    /**
     * Why the most recent [bootstrap] failed; null once one succeeds. Kept as
     * thrown — [lastError] flattens anything that isn't a [SalesError] into
     * [SalesError.Network] — so [SalesCentral.start] can tell an offline
     * device from a server rejection or a Play Integrity failure (1.4.2, the
     * Swift SDK's 130fbfa).
     */
    @Volatile
    internal var lastBootstrapError: Throwable? = null
        private set

    // Single-flight guard for concurrent bootstrap callers.
    private val bootstrapMutex = Mutex()

    /**
     * Sync the store's user + subscription state after an out-of-band
     * purchase / receipt upload (e.g. [SalesCentral.purchase]). UI
     * re-renders immediately without waiting for the next refresh.
     */
    suspend fun syncAfterPurchase(user: SalesUser?) {
        user?.let { _user.value = it }
        readSubscription()?.let { _subscription.value = it }
    }

    /**
     * A `currentSubscription()` read for the session it was sent in: null when it failed, or when
     * the session changed while it was on the wire (an account switch, a restore, a sign-out) —
     * that answer belongs to the abandoned session and must not reach [subscription] or [user].
     */
    private suspend fun readSubscription(): CurrentSubscriptionResponse? {
        val epoch = client.sessionEpochSnapshot()
        val sub = try {
            client.currentSubscription()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (!client.isCurrentSession(epoch)) {
            SalesLog.info(SalesLog.Category.SDK, "dropped a subscription read answered after the session changed")
            return null
        }
        return sub
    }

    /** Runs [write] only when the session is still the one [epoch] was taken in. */
    private inline fun ifCurrentSession(epoch: Long, write: () -> Unit) {
        if (client.isCurrentSession(epoch)) write()
    }

    // ------------------------------------------------------------------

    /**
     * Call once on app launch. Ensures a user exists, refreshes their
     * subscription state, and wires up the session tracker. (The Play
     * Billing purchase observer is wired by [SalesCentral.start].)
     */
    suspend fun bootstrap(context: UserContext? = null) {
        try {
            _user.value = if (context != null) client.ensureUser(context) else client.ensureUser()
            lastBootstrapError = null
            _products.value = client.configuredProducts
            _retention.value = client.retentionStatus
            if (client.analyticsOnly) {
                // Server says this platform is analytics-only: no subscription
                // fetch, no foreground re-sync. Sessions still track.
                SalesLog.info(SalesLog.Category.SDK, "bootstrap — analyticsOnly (server): skipping subscription fetch + foreground refresh")
            } else {
                val epoch = client.sessionEpochSnapshot()
                val sub = try {
                    client.currentSubscription()
                } catch (_: Exception) {
                    null
                }
                // A switch (or restore) while the read was on the wire: the answer is the old
                // session's, and the switch has already set the new one's.
                if (client.isCurrentSession(epoch)) _subscription.value = sub
                // Re-sync subscription/premium from the server whenever the app
                // returns to the foreground (catches renewals / refunds on resume),
                // after kicking off the Play purchase sweep (see foregroundHook).
                sessionTracker.onForeground = {
                    foregroundHook?.invoke()
                    refreshSubscription()
                }
                onBootstrapped?.invoke()
            }
            sessionTracker.start()
        } catch (e: SalesError) {
            lastBootstrapError = e
            _lastError.value = e
        } catch (e: Exception) {
            lastBootstrapError = e
            _lastError.value = SalesError.Network(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Single-flight bootstrap. Concurrent callers await the SAME in-flight
     * attempt — so the SDK never fires two `createOrFetch` requests and
     * double-creates a user — and a failed attempt (e.g. offline first
     * launch) leaves [didBootstrap] false so the next call retries.
     */
    suspend fun ensureBootstrapped(context: UserContext? = null) {
        if (didBootstrap) return
        bootstrapMutex.withLock {
            if (didBootstrap) return
            bootstrap(context)
            if (_user.value != null) didBootstrap = true
        }
    }

    /**
     * Restore this device's Play purchases and report THIS call's outcome —
     * the call to wire to a "Restore purchases" button. See
     * [RestorePurchasesOutcome] for what each case means (in particular why
     * `restored == false` is a success, not a failure, and needs its own
     * copy); [restorePurchases] is the fire-and-forget variant.
     *
     * Runs, in order: the analytics-only guard, [SalesClient.restorePurchases]
     * with the device's current Play receipts (the provider [SalesCentral]
     * wires), then mirrors `user` / `products` / `retention` from the
     * response and refreshes [subscription] with a `currentSubscription()`
     * read. All of that happens synchronously, before this returns, so a
     * caller may read [user] / [subscription] `.value` straight after the
     * call and see the restored state — there is no coroutine hand-off to
     * race against.
     *
     * Never swallows: a failure comes back as [RestorePurchasesOutcome.Failed]
     * AND is written to [lastError] (so anything observing that flow sees
     * exactly what it used to), with [user] / [products] / [retention] /
     * [subscription] left untouched. A failed subscription refresh after a
     * successful restore is NOT a failure — it is reported on
     * [RestorePurchasesOutcome.Completed.subscriptionRefreshError] with
     * [subscription] set to null, as before. A non-[SalesError] exception is
     * wrapped as [SalesError.Network], as everywhere else in this class; a
     * `CancellationException` propagates and is never recorded.
     */
    suspend fun restorePurchasesResult(): RestorePurchasesOutcome {
        val result = try {
            if (client.analyticsOnly) throw SalesError.InvalidState("analytics_only")
            client.restorePurchases()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SalesError) {
            _lastError.value = e
            return RestorePurchasesOutcome.Failed(e)
        } catch (e: Exception) {
            val wrapped = SalesError.Network(e.message ?: e.javaClass.simpleName)
            _lastError.value = wrapped
            return RestorePurchasesOutcome.Failed(wrapped)
        }
        _user.value = result.user
        _products.value = client.configuredProducts
        _retention.value = client.retentionStatus
        var refreshError: SalesError? = null
        val epoch = client.sessionEpochSnapshot()
        val subscription = try {
            client.currentSubscription()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SalesError) {
            refreshError = e
            null
        } catch (e: Exception) {
            refreshError = SalesError.Network(e.message ?: e.javaClass.simpleName)
            null
        }
        // Only for the restored session: a switch meanwhile has set its own.
        ifCurrentSession(epoch) { _subscription.value = subscription }
        return RestorePurchasesOutcome.Completed(result, subscription, refreshError)
    }

    /**
     * Fire-and-forget restore for callers that only observe the store's
     * flows: delegates to [restorePurchasesResult] and discards the outcome,
     * so there is one restore code path. Never throws — a failure is only
     * visible through [lastError], which cannot attribute it to this call
     * rather than any other writer. A restore button wants
     * [restorePurchasesResult] instead.
     */
    suspend fun restorePurchases() {
        restorePurchasesResult()
    }

    /**
     * Re-pull subscription + premium from the server (a cheap GET) and apply
     * the server-reconciled premium to the cached user, so [isPaid] / [tier]
     * reflect the latest server state. Lightweight — call on app resume or
     * before showing a paywall. [bootstrap] also wires this to fire
     * automatically when the app returns to the foreground, and the Play
     * observer fires it after an out-of-band purchase was applied.
     *
     * On success [user] is rebuilt from [SalesClient.currentUser] — the
     * client's snapshot is updated by every receipt upload, including the
     * observer path's (`applyReceipts`), which never writes this store — with
     * the fetched `premium` applied on top. So a consumable that Play
     * delivered out of band (a pending purchase resolving, the launch sweep
     * after a process death, a purchase completing after its screen is gone)
     * shows up in `user.credits.balance` here (1.4.1; before, only `premium`
     * was copied and the observer-path grant never reached [user]). The
     * premium always comes from this call's GET, never from the client's
     * snapshot, which may predate an earlier refresh. A failed GET leaves
     * [user] and [subscription] untouched, and so does one answered after the
     * session changed (an account switch, a restore or a sign-out meanwhile).
     *
     * Note: [isPaid] / [tier] are already expiry-aware locally (they respect
     * `expiresAt` with no network), so this is for re-syncing server changes
     * like renewals / refunds, not for catching plain time-based expiry.
     */
    suspend fun refreshSubscription() {
        if (client.analyticsOnly) return
        val sub = readSubscription() ?: return
        _subscription.value = sub
        _user.value = (client.currentUser ?: _user.value)?.copy(premium = sub.premium)
    }

    /** Upload a single receipt — for the post-purchase flow. */
    suspend fun applyReceipt(receipt: String) {
        try {
            val epoch = client.sessionEpochSnapshot()
            val r = client.applyReceipt(receipt)
            ifCurrentSession(epoch) { r.user?.let { _user.value = it } }
            readSubscription()?.let { _subscription.value = it }
        } catch (e: SalesError) {
            _lastError.value = e
        } catch (e: Exception) {
            _lastError.value = SalesError.Network(e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun spendCredits(amount: Int, reason: String, idempotencyKey: String? = null): Credits {
        val epoch = client.sessionEpochSnapshot()
        val credits = client.spendCredits(amount, reason, idempotencyKey)
        // Mutate `user` so UI updates without a re-fetch — only the session it was spent in.
        ifCurrentSession(epoch) { _user.value = _user.value?.copy(credits = credits) }
        return credits
    }

    /**
     * Claim today's retention reward. Updates [user] (credits) and
     * [retention] so UI re-renders without a re-fetch. Throws the same
     * [SalesError]s as [SalesClient.claimReward] — branch on
     * `e.code == "already_claimed"` etc.
     */
    suspend fun claimReward(): RetentionClaimResult {
        val epoch = client.sessionEpochSnapshot()
        val result = client.claimReward()
        ifCurrentSession(epoch) {
            result.retention?.let { _retention.value = it }
            _user.value = _user.value?.copy(credits = result.credits)
        }
        return result
    }

    /** 1.7.0: see [SalesClient.isPromoCodeRedemptionAvailable]. */
    val isPromoCodeRedemptionAvailable: Boolean get() = client.isPromoCodeRedemptionAvailable

    /** 1.7.0: see [SalesClient.redeemPromoCode]; on success [user] becomes the server's fresh user. */
    suspend fun redeemPromoCode(code: String): PromoRedemptionResult {
        val epoch = client.sessionEpochSnapshot()
        val result = client.redeemPromoCode(code)
        if (result is PromoRedemptionResult.Redeemed && result.user != null) ifCurrentSession(epoch) { _user.value = result.user }
        return result
    }

    /**
     * See [SalesClient.linkAccount]. When the phone switched to the account holder's session,
     * [user], [products] and [retention] mirror the refreshed client and the subscription is
     * re-read.
     */
    suspend fun linkAccount(firebaseIdToken: String): LinkAccountResult {
        val epoch = client.sessionEpochSnapshot()
        val result = try {
            client.linkAccount(firebaseIdToken)
        } catch (e: CancellationException) {
            // The client writes a switch before its post-switch refresh, which a cancelled caller
            // stops: when the session moved, the store still follows it (nothing here suspends).
            if (!client.isCurrentSession(epoch)) adoptSession(client.currentUser)
            throw e
        }
        if (result.switched) {
            adoptSession(client.currentUser ?: result.user)
            refreshSubscription()
        }
        return result
    }

    /** The client's session after a switch, copied into the flows. */
    private fun adoptSession(user: SalesUser?) {
        if (user != null) _user.value = user
        _products.value = client.configuredProducts
        _retention.value = client.retentionStatus
        // The previous identity's rows are not the holder's: none until the re-read answers.
        _subscription.value = null
    }

    /** See [SalesClient.cancelWebSubscription]; then [subscription] is re-read. */
    suspend fun cancelWebSubscription(): WebSubscription {
        val result = client.cancelWebSubscription()
        refreshSubscription()
        return result
    }

    /** See [SalesClient.resumeWebSubscription]; then [subscription] is re-read. */
    suspend fun resumeWebSubscription(): WebSubscription {
        val result = client.resumeWebSubscription()
        refreshSubscription()
        return result
    }

    /** Set a single user property. See [SalesClient.setUserProperty]. */
    suspend fun setUserProperty(key: String, value: SalesPropertyValue?) {
        try {
            _user.value = client.setUserProperty(key, value)
        } catch (e: SalesError) {
            _lastError.value = e
        } catch (e: Exception) {
            _lastError.value = SalesError.Network(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Set multiple user properties in one round-trip. See [SalesClient.setUserProperties]. */
    suspend fun setUserProperties(properties: Map<String, SalesPropertyValue?>) {
        try {
            _user.value = client.setUserProperties(properties)
        } catch (e: SalesError) {
            _lastError.value = e
        } catch (e: Exception) {
            _lastError.value = SalesError.Network(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Log a custom event. Enqueue-only, never blocks or throws — see
     * [SalesClient.track]. Safe to call before [bootstrap] has established a
     * user: the SDK's outbox holds the event (with [occurredAt], stamped at
     * this call by default) and delivers it once a user token exists.
     */
    fun track(
        name: String,
        properties: Map<String, Any?> = emptyMap(),
        occurredAt: Instant = Instant.now(),
    ) {
        client.track(name, properties, occurredAt)
    }

    /**
     * Register event ("super") properties merged into every subsequent
     * [track] call — see [SalesClient.setEventProperties]. In-memory; safe
     * to call before [bootstrap].
     */
    fun setEventProperties(properties: Map<String, Any?>) = client.setEventProperties(properties)

    /** Register (or update) a single event property. See [SalesClient.setEventProperty]. */
    fun setEventProperty(key: String, value: Any?) = client.setEventProperty(key, value)

    /** Stop attaching [key] to future events. See [SalesClient.removeEventProperty]. */
    fun removeEventProperty(key: String) = client.removeEventProperty(key)

    /** Drop all registered event properties. See [SalesClient.clearEventProperties]. */
    fun clearEventProperties() = client.clearEventProperties()

    // ------------------------------------------------------------------
    // Convenience accessors
    // ------------------------------------------------------------------

    val isPaid: Boolean get() = _user.value?.isPaid ?: false
    val isInTrial: Boolean get() = _user.value?.isInTrial ?: false
    val creditBalance: Int get() = _user.value?.credits?.balance ?: 0

    /** Credits bought but still on a drip-unlock schedule (not spendable yet). */
    val lockedCredits: Int get() = _user.value?.credits?.locked ?: 0

    /** When the next drip tranche unlocks. Null when nothing is locked. */
    val nextCreditUnlockAt: Instant? get() = _user.value?.credits?.nextUnlockAt

    val tier: String get() = _user.value?.premium?.effectiveTier ?: "free"

    /** True when a retention reward is claimable right now. */
    val rewardAvailable: Boolean get() = _retention.value?.available ?: false

    /** Effects for a product id from the mirrored catalog (empty if unknown). */
    fun effects(forProductId: String): List<ProductEffect> =
        _products.value.firstOrNull { it.productId == forProductId }?.effects ?: emptyList()

    // ------------------------------------------------------------------
    // Paywalls / remote config / experiments
    // ------------------------------------------------------------------

    /**
     * Fetch a server-defined paywall. Surfaces errors into [lastError]
     * and returns null — convenient for UI code.
     */
    suspend fun paywall(key: String): SalesPaywall? = try {
        client.paywall(key)
    } catch (e: SalesError) {
        _lastError.value = e
        null
    } catch (e: Exception) {
        _lastError.value = SalesError.Network(e.message ?: e.javaClass.simpleName)
        null
    }

    /**
     * Same coerce-or-default behaviour as [SalesClient.remoteConfig].
     * Synchronous — reads the cache populated by the most recent
     * bootstrap / refresh.
     */
    fun <T> remoteConfig(key: String, fallback: T): T = client.remoteConfig(key, fallback)

    /** Pull the user's active variant assignments. */
    fun activeExperiments(): Map<String, String> = client.activeExperiments()

    /**
     * Play named the account's country after [SalesCentral.start] stopped
     * waiting, and it is not the one the bootstrap carried: send the user
     * context again. Bootstraps first — a refresh without a token does
     * nothing, so an answer landing before the first user exists (a first
     * launch, its bootstrap still in flight) would be lost for the process.
     */
    internal suspend fun refreshAfterLatePlayCountry() {
        ensureBootstrapped()
        refreshConfig()
    }

    /** Force-refresh the bundled config from the server. */
    suspend fun refreshConfig() {
        try {
            client.refreshConfig()
        } catch (e: SalesError) {
            _lastError.value = e
        } catch (e: Exception) {
            _lastError.value = SalesError.Network(e.message ?: e.javaClass.simpleName)
        }
    }
}
