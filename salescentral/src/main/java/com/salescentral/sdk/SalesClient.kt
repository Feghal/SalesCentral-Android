package com.salescentral.sdk

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The single entry point for talking to the SalesCentral backend.
 *
 * Every network-bound method is `suspend` — call them from any coroutine.
 * The analytics calls ([track], [trackBatch], [recordSession]) are the
 * exception: they are plain functions that only queue into the in-memory
 * analytics outbox and return immediately; the SDK's own drain coroutine
 * performs the sends (see "Analytics outbox" below). The client owns the
 * user JWT (read/written through the configured [TokenStore]) and
 * transparently re-issues it on calls that return one.
 *
 * Typical lifecycle:
 *
 * ```kotlin
 * val client = SalesClient(config)
 * val user = client.ensureUser()          // first launch
 * // PlayBillingConnector observes purchases and auto-uploads them.
 * // On the user tapping "Restore Purchases":
 * client.restorePurchases()
 * ```
 *
 * Most apps never construct this directly — use the [SalesCentral] facade.
 */
class SalesClient(
    private val config: SalesConfig,
    private val transport: HttpTransport = UrlConnectionTransport(),
    private val attestService: DeviceAttestService = UnsupportedAttestService(),
    internal val androidContext: Context? = null,
    /**
     * Source of `occurredAt` for [track]. Injected so tests can prove an
     * event carries its ENQUEUE time, not its send time.
     */
    private val clock: Clock = Clock.systemUTC(),
    /**
     * Scope the analytics drain coroutine runs on. Defaults to the SDK's own
     * background scope; tests pass a scope driven by their test scheduler.
     */
    private val outboxScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    private val tokenStore: TokenStore = config.tokenStore
        ?: throw IllegalStateException(
            "SalesConfig.tokenStore is null — construct the client via SalesCentral.configure(context, config), " +
                "or pass a TokenStore in the config.",
        )

    /**
     * Where a shared createOrFetchUser fetch runs (see [ensureUser]): owned
     * by no single caller, so one caller being cancelled does not cancel the
     * fetch the others joined. `internal var` (like [networkMonitorFactory])
     * so tests can point it at their scheduler.
     */
    internal var requestScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Server-driven analytics-only (SDK 1.3.0). Android has no client-side
     * key: the server's per-platform hint, delivered in every config bundle,
     * is the only source. Seeded from the TokenStore cache so relaunches are
     * right before bootstrap; `@Volatile` because the facade reads it from
     * other threads.
     */
    @Volatile private var serverAnalyticsOnly: Boolean = tokenStore.readServerAnalyticsOnly() ?: false
    val analyticsOnly: Boolean get() = serverAnalyticsOnly

    /** First statement of every transaction API. */
    private fun guardTransactionsAllowed(operation: String) {
        if (serverAnalyticsOnly) {
            SalesLog.warn(SalesLog.Category.SDK, "$operation blocked — server reports analyticsOnly for this platform")
            throw SalesError.InvalidState("analytics_only")
        }
    }

    /** Absorb the server's hint when the bundle carries it (absent ≠ false). */
    private fun absorbAnalyticsOnly(resp: JSONObject) {
        if (resp.has("analyticsOnly") && !resp.isNull("analyticsOnly")) {
            val v = resp.getBoolean("analyticsOnly")
            serverAnalyticsOnly = v
            tokenStore.writeServerAnalyticsOnly(v)
        }
    }

    // ------------------------------------------------------------------
    // State (guarded by `lock`; snapshots returned to callers)
    // ------------------------------------------------------------------

    private val lock = Any()

    /**
     * Bumped (under [lock], together with the token and user) whenever the session is replaced:
     * [linkAccount] switches, [restorePurchases] adopts the purchases' owner, [clearUser] signs out.
     * A request remembers the epoch it was sent in; when its answer lands in a later epoch it
     * belongs to the abandoned session, so it must not write a token, the user, credits, retention
     * or premium, or wipe the new session on a 401.
     */
    private var sessionEpoch = 0L
    private fun currentEpoch(): Long = synchronized(lock) { sessionEpoch }

    /**
     * Whether the stored token is a session adopted from [linkAccount] (a switched holder token),
     * persisted next to it ([TokenStore.readLinkedSession]). Set only by a switch; cleared whenever
     * the token is replaced by anything else — a re-mint, a 401 wipe, [restorePurchases],
     * [clearUser]. A linkAccount that does not switch leaves it: the token is unchanged, so the
     * session is still the switched one (the server answers "already the holder" on every re-link).
     * Guarded by [lock].
     */
    private var linkedSession: Boolean = tokenStore.readLinkedSession()

    /** Under [lock]. */
    private fun setLinkedSession(linked: Boolean) {
        if (linkedSession == linked) return
        linkedSession = linked
        tokenStore.writeLinkedSession(linked)
    }

    /** A linked session was replaced by this install's own: tell the app, so it links again. Never under [lock]. */
    private fun announceSessionReplaced(how: String) {
        SalesLog.info(SalesLog.Category.SDK, "the session adopted from linkAccount was replaced ($how) — announcing sessionReplaced")
        try {
            onSessionReplaced?.invoke()
        } catch (e: Exception) {
            SalesLog.warn(SalesLog.Category.SDK, "sessionReplaced listener threw: ${e.javaClass.simpleName}")
        }
    }

    /** The session a request is sent in: its epoch and the user token, read together under [lock]. */
    private class SessionSnapshot(val epoch: Long, val userToken: String?)

    private fun sessionSnapshot(): SessionSnapshot = synchronized(lock) { SessionSnapshot(sessionEpoch, tokenStore.read()) }

    /** For [SalesStore]: snapshot the epoch before a request, and drop its answer when [isCurrentSession] says it moved. */
    internal fun sessionEpochSnapshot(): Long = currentEpoch()

    internal fun isCurrentSession(epoch: Long): Boolean = currentEpoch() == epoch

    /** Runs [write] under [lock] only while [epoch] is still the session's; false (nothing written) once it moved. */
    private inline fun writeIfCurrent(epoch: Long, what: String, write: () -> Unit): Boolean {
        val current = synchronized(lock) {
            (epoch == sessionEpoch).also { if (it) write() }
        }
        if (!current) SalesLog.info(SalesLog.Category.SDK, "dropped $what answered after the session changed")
        return current
    }

    private var _currentUser: SalesUser? = null
    private var _configuredProducts: List<SalesProduct> = emptyList()
    private var _paywallsByKey: Map<String, SalesPaywall> = emptyMap()
    private var _remoteConfigCache: Map<String, SalesAnyValue> = emptyMap()
    private var _experimentAssignments: Map<String, String> = emptyMap()
    private var _retentionStatus: RetentionStatus? = null

    /**
     * Registered ("super") event properties — see [setEventProperties].
     * Deliberately NOT reset by [clearUser]: they are app-level
     * registrations (re-registered each launch), not user state — same as
     * the Swift SDK.
     */
    private var _superProperties: Map<String, Any?> = emptyMap()

    val currentUser: SalesUser? get() = synchronized(lock) { _currentUser }

    /**
     * Called when a session adopted from [linkAccount] is replaced by this install's own (a tokenless
     * re-mint after `403 token_key_mismatch`, or a non-attest 401 wipe). [SalesCentral] points it at
     * [SalesCentral.sessionReplaced]. Must not block.
     */
    internal var onSessionReplaced: (() -> Unit)? = null

    private val _webCheckout = MutableStateFlow<WebCheckout?>(null)

    /**
     * The web (FreeKassa) products this user is offered, from the bootstrap's
     * `webCheckout`; null when the server offers none. Replaced only by a
     * response that carries the key, and cleared with the session.
     */
    val webCheckout: StateFlow<WebCheckout?> = _webCheckout.asStateFlow()

    private fun absorbWebCheckout(resp: JSONObject) {
        if (resp.has("webCheckout")) _webCheckout.value = resp.optJSONObject("webCheckout")?.let { WebCheckout.fromJson(it) }
    }

    /**
     * Google Play SKU strings registered for this app in the SalesCentral
     * admin. Populated by the most recent ensureUser / restorePurchases
     * response so the SDK can ask Play Billing for products without the
     * integrator hard-coding identifiers.
     */
    val configuredProductIds: List<String>
        get() = synchronized(lock) { _configuredProducts.map { it.productId } }

    /** Full registered catalog (incl. effects), refreshed from every config bundle. */
    val configuredProducts: List<SalesProduct> get() = synchronized(lock) { _configuredProducts }

    /** Effects configured for a given product id (empty if unknown). */
    fun effects(forProductId: String): List<ProductEffect> =
        configuredProducts.firstOrNull { it.productId == forProductId }?.effects ?: emptyList()

    /**
     * Server-defined paywalls, keyed by `key`. Refreshed on every
     * ensureUser / updateContext / restorePurchases call.
     */
    val paywallsByKey: Map<String, SalesPaywall> get() = synchronized(lock) { _paywallsByKey }

    /**
     * Server-defined remote config, keyed by config key. Same refresh
     * cadence as [paywallsByKey].
     */
    val remoteConfigCache: Map<String, SalesAnyValue> get() = synchronized(lock) { _remoteConfigCache }

    /**
     * User's current experiment assignments, keyed by experiment key.
     * Stable for the lifetime of each experiment.
     */
    val experimentAssignments: Map<String, String> get() = synchronized(lock) { _experimentAssignments }

    /**
     * Retention-reward claim status (daily login credits / streaks).
     * Refreshed on every ensureUser / restorePurchases / claimReward call.
     * Null until the first round-trip, or on servers without the feature.
     */
    val retentionStatus: RetentionStatus? get() = synchronized(lock) { _retentionStatus }

    /**
     * Supplies the device's current Play purchase receipts when
     * [restorePurchases] is called without explicit receipts. Wired by
     * [SalesCentral] to the Play Billing connector's query.
     */
    internal var receiptsProvider: (suspend () -> List<String>)? = null

    // ------------------------------------------------------------------
    // User lifecycle
    // ------------------------------------------------------------------

    /**
     * The country of the user's Play account (upper-case ISO alpha-2), set by
     * [PlayBillingConnector.playCountry]; sent as `billing.playCountry`.
     */
    @Volatile
    internal var playCountry: String? = null
        set(value) {
            field = isoCountry(value)
        }

    /** The SIM's country (`TelephonyManager.simCountryIso`); null on any failure or without a context. */
    internal var simCountryProvider: () -> String? = {
        try {
            val tm = androidContext?.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            tm?.simCountryIso
        } catch (_: Exception) {
            null
        }
    }

    private fun billingContext(): BillingContext? {
        val billing = BillingContext(playCountry, isoCountry(try { simCountryProvider() } catch (_: Exception) { null }))
        return billing.takeIf { it.hasAny() }
    }

    private fun defaultUserContext(): UserContext =
        (androidContext?.let { UserContext.current(it) } ?: UserContext()).also { it.billing = billingContext() }

    /**
     * "Ensure I have a user." On first launch this creates a guest user
     * and saves the returned JWT to the token store. On subsequent launches
     * (with the JWT present) it fetches the existing user and merges any
     * context you passed in.
     */
    suspend fun ensureUser(context: UserContext = defaultUserContext()): SalesUser {
        context.clientId = clientId() // idempotent-create key (see clientId())
        val session = sessionSnapshot()
        val epoch = session.epoch
        val attachUserToken = session.userToken != null
        val body = context.toJson()
        // Concurrent calls that would send the identical request — the
        // bootstrap, a foreground refresh, a paywall cache miss at app start —
        // share one round trip: one challenge, one Play Integrity token
        // (1.4.2, the Swift SDK's 130fbfa). A call whose body differs (a push
        // token, new context) is never merged. Keyed by the canonical body
        // plus whether a user token rides along, so the tokenless re-mint
        // inside a 403 token_key_mismatch never joins the fetch it repairs.
        val key = JsonUtil.canonical(body) + (if (attachUserToken) "#token" else "#tokenless") + "@$epoch"
        val (fetch, owner) = synchronized(userFetchLock) {
            userFetchesInFlight[key]?.let { it to false } ?: run {
                val started = requestScope.async(start = CoroutineStart.LAZY) {
                    absorbBundle(
                        request(
                            SalesConfig.Endpoint.CREATE_OR_FETCH_USER,
                            method = "POST",
                            body = body,
                            attachUserToken = attachUserToken,
                            session = session,
                        ),
                        epoch,
                    )
                }
                userFetchesInFlight[key] = started
                started to true
            }
        }
        if (owner) {
            fetch.invokeOnCompletion {
                synchronized(userFetchLock) { if (userFetchesInFlight[key] === fetch) userFetchesInFlight.remove(key) }
            }
            fetch.start()
        }
        return fetch.await()
    }

    /** createOrFetchUser requests in flight (see [ensureUser]). */
    private val userFetchLock = Any()
    private val userFetchesInFlight = HashMap<String, Deferred<SalesUser>>()

    /**
     * Stable client id (UUID) persisted in the token store, generated once
     * per install. Sent on `createOrFetchUser` so a tokenless retry — offline
     * first launch, or a create whose response was lost — resolves to the
     * SAME server user instead of creating a duplicate.
     */
    private fun clientId(): String {
        tokenStore.readClientId()?.let { return it }
        val id = UUID.randomUUID().toString()
        tokenStore.writeClientId(id)
        return id
    }

    /**
     * Common path for every endpoint that returns a config bundle.
     * Persists the rotated token, refreshes the in-memory caches.
     */
    private fun absorbBundle(resp: JSONObject, epoch: Long): SalesUser {
        val user = resp.optJSONObject("user")?.let { SalesUser.fromJson(it) }
            ?: throw SalesError.Decoding("bundle response: missing 'user'")
        // One locked block decides stale-or-current AND performs every session write (token, user,
        // caches, web checkout), so a switch can never land between the check and the writes.
        // Side effects that must not run under the lock come after, and only for a current answer.
        // JsonUtil.optString: Android's org.json answers "null" for a JSON null.
        val token = JsonUtil.optString(resp, "token")
        val stale = synchronized(lock) {
            if (epoch != sessionEpoch) return@synchronized true
            if (token != null) tokenStore.write(token)
            _currentUser = user
            _configuredProducts = resp.optJSONArray("products")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { SalesProduct.fromJson(it) }
                }
            } ?: emptyList()
            // Only replace each cache when the response actually carries it — a
            // lean/older response that omits a block must not WIPE the cache.
            resp.optJSONArray("paywalls")?.let { arr ->
                _paywallsByKey = (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { SalesPaywall.fromJson(it) }
                }.associateBy { it.key }
            }
            resp.optJSONObject("remoteConfig")?.let { _remoteConfigCache = SalesAnyValue.mapFrom(it) }
            resp.optJSONObject("experimentAssignments")?.let { ea ->
                _experimentAssignments = ea.keys().asSequence().mapNotNull { key ->
                    JsonUtil.optString(ea, key)?.let { key to it }
                }.toMap()
            }
            resp.optJSONObject("retention")?.let { _retentionStatus = RetentionStatus.fromJson(it) }
            absorbWebCheckout(resp)
            false
        }
        if (stale) {
            SalesLog.info(SalesLog.Category.SDK, "dropped a bundle answered after an account switch")
            return currentUser ?: user
        }
        absorbAnalyticsOnly(resp)
        // A user now exists: anything queued before it (app_launch fired
        // ahead of bootstrap, an offline stretch) can go. Fire and forget so
        // bootstrap latency isn't extended by the flush.
        if (!outbox.isEmpty) requestFlush()
        SalesLog.debug(
            SalesLog.Category.SDK,
            "absorbed bundle — user=${user.id} products=${configuredProductIds.size} " +
                "paywalls=${paywallsByKey.size} remoteConfig=${remoteConfigCache.size} " +
                "experiments=${experimentAssignments.size} rewardAvailable=${retentionStatus?.available ?: false}",
        )
        return user
    }

    /**
     * Update context on the current user — locale change, consent flip,
     * push token, etc. Same wire format as [ensureUser], always behaves as
     * a fetch since the token is required.
     */
    suspend fun updateContext(context: UserContext): SalesUser {
        if (tokenStore.read() == null) {
            throw SalesError.InvalidState("no user token — call ensureUser first")
        }
        return ensureUser(context)
    }

    /**
     * Set a single user property — caller-defined attributes like name,
     * email, plan_intent, etc. that the admin can search and display.
     * Pass null to delete the key.
     *
     * Keys must match `[A-Za-z0-9_.-]{1,64}`; values must be strings
     * (≤1024 chars), finite numbers, or booleans. Out-of-spec entries
     * are silently dropped server-side — the SDK doesn't pre-validate
     * so that future server-side relaxations don't require a new SDK.
     */
    suspend fun setUserProperty(key: String, value: SalesPropertyValue?): SalesUser =
        setUserProperties(mapOf(key to value))

    /**
     * Set multiple user properties in one round-trip. Null values delete
     * their key; non-null values upsert.
     */
    suspend fun setUserProperties(properties: Map<String, SalesPropertyValue?>): SalesUser {
        if (tokenStore.read() == null) {
            throw SalesError.InvalidState("no user token — call ensureUser first")
        }
        if (properties.isEmpty()) {
            // Nothing to update — surface the current user without a
            // round-trip. Mirrors the no-op behaviour callers expect.
            currentUser?.let { return it }
            return ensureUser()
        }
        val wire = JSONObject()
        for ((key, value) in properties) {
            // A JSON null means "delete this key"; omitting the field would
            // read as "leave this key alone" server-side.
            wire.put(key, value?.toJsonValue() ?: JSONObject.NULL)
        }
        val session = sessionSnapshot()
        val resp = request(
            SalesConfig.Endpoint.CREATE_OR_FETCH_USER,
            method = "POST",
            body = JSONObject().put("properties", wire),
            attachUserToken = true,
            session = session,
        )
        return absorbBundle(resp, session.epoch)
    }

    /**
     * Recover the user that owns the given Play purchase(s). Pulls the
     * device's current Play Billing purchases automatically when [receipts]
     * is omitted (requires the [SalesCentral] facade to have wired billing).
     */
    suspend fun restorePurchases(
        receipts: List<String>? = null,
        context: UserContext = defaultUserContext(),
    ): RestoreResult {
        guardTransactionsAllowed("restorePurchases")
        val receiptList = receipts ?: receiptsProvider?.invoke() ?: emptyList()
        if (receiptList.isEmpty()) {
            // No prior purchases on this device — fall back to a plain
            // create-or-fetch so the caller always ends up with a usable
            // user record.
            val user = ensureUser(context)
            return RestoreResult(
                token = tokenStore.read() ?: "",
                user = user,
                restored = false,
                applied = emptyList(),
            )
        }
        val body = JSONObject().apply {
            put("receipts", JSONArray(receiptList))
            context.device?.let { put("device", it.toJson()) }
            context.app?.let { put("app", it.toJson()) }
            context.locale?.let { put("locale", it.toJson()) }
            context.network?.let { put("network", it.toJson()) }
            context.marketing?.let { put("marketing", it.toJson()) }
            context.consent?.let { put("consent", it.toJson()) }
            context.billing?.takeIf { it.hasAny() }?.let { put("billing", it.toJson()) }
        }
        val respJson = request(
            SalesConfig.Endpoint.RESTORE_USER,
            method = "POST",
            body = body,
            attachUserToken = false,
        )
        val resp = RestoreResult.fromJson(respJson)
        // The purchases' owner replaces the session: a new epoch, so nothing sent before the
        // restore can write over it (see [sessionEpoch]).
        synchronized(lock) {
            tokenStore.write(resp.token)
            setLinkedSession(false)
            _currentUser = resp.user
            resp.products?.let { _configuredProducts = it }
            resp.paywalls?.let { pw -> _paywallsByKey = pw.associateBy { it.key } }
            resp.remoteConfig?.let { _remoteConfigCache = it }
            resp.experimentAssignments?.let { _experimentAssignments = it }
            sessionEpoch++
        }
        if (!outbox.isEmpty) requestFlush()
        absorbAnalyticsOnly(respJson)
        absorbWebCheckout(respJson)
        return resp
    }

    /**
     * Sign the user out locally. Doesn't invalidate the server-side JWT
     * (it'll just naturally expire); call this when the user explicitly
     * signs out or when you want to start fresh.
     *
     * Also wipes the stable `clientId`, so the next [ensureUser] creates a
     * genuinely NEW guest user instead of de-duplicating back to this one —
     * a real identity reset (useful for testing). Also empties the analytics
     * outbox (queued events belonged to the identity being discarded).
     */
    fun clearUser() {
        // A new epoch: an answer to a request sent before the sign-out cannot bring the session back.
        synchronized(lock) {
            tokenStore.clear()
            tokenStore.clearClientId()
            setLinkedSession(false)
            _currentUser = null
            _paywallsByKey = emptyMap()
            _remoteConfigCache = emptyMap()
            _experimentAssignments = emptyMap()
            sessionEpoch++
        }
        _webCheckout.value = null
        // The outbox is memory-only and unconditional here: anything queued
        // — including an event tracked moments ago that hasn't sent yet —
        // is gone, not just for this user but for good. Callers that need a
        // final event delivered (a `sign_out`-style one, say) must `await
        // flush()` before calling this. No behaviour change, just visibility
        // into how often that guidance is skipped.
        val pendingDropped = outbox.count
        outbox.removeAll()
        if (pendingDropped > 0) {
            SalesLog.warn(
                SalesLog.Category.OUTBOX,
                "clearUser() dropped $pendingDropped queued analytics item(s) that had not been sent yet",
            )
        }
        stopOutboxReconnectMonitorIfDrained()
    }

    // ------------------------------------------------------------------
    // Paywalls / remote config / experiments
    // ------------------------------------------------------------------

    /**
     * Fetch a server-defined paywall by key.
     *
     * Reads from the cache populated by the most recent ensureUser /
     * updateContext / restorePurchases. If the key isn't cached the SDK
     * refreshes the bundle (single round-trip) and tries again — that way
     * a paywall added in the admin reaches the app without a relaunch.
     */
    suspend fun paywall(key: String): SalesPaywall {
        paywallsByKey[key]?.let {
            SalesLog.debug(SalesLog.Category.PAYWALL, "paywall($key) — cache hit, ${it.productIds.size} product(s)")
            return it
        }
        SalesLog.info(SalesLog.Category.PAYWALL, "paywall($key) — cache miss, refreshing bundle")
        refreshConfig()
        val pw = paywallsByKey[key]
        if (pw == null) {
            SalesLog.warn(SalesLog.Category.PAYWALL, "paywall($key) — still not found after refresh")
            throw SalesError.InvalidState("paywall not found: $key")
        }
        SalesLog.info(SalesLog.Category.PAYWALL, "paywall($key) — found after refresh, ${pw.productIds.size} product(s)")
        return pw
    }

    /**
     * Look up a remote-config value, falling back to [fallback] if the
     * key is missing or the value can't be coerced to the same type.
     * Synchronous — reads from the in-memory cache.
     *
     * Supported types: String, Int, Double, Boolean. For richer shapes
     * (arrays / nested objects), read [remoteConfigCache] directly and
     * pattern-match on [SalesAnyValue].
     */
    fun <T> remoteConfig(key: String, fallback: T): T {
        val v = remoteConfigCache[key] ?: return fallback
        return v.coerced(fallback)
    }

    /**
     * Currently-active experiment assignments, keyed by experiment key.
     * Useful when you want to log the user's variant alongside your own
     * analytics events.
     */
    fun activeExperiments(): Map<String, String> = experimentAssignments

    /**
     * Refresh the paywall / remote-config / experiment cache from the
     * server. No-op against a logged-out user.
     */
    suspend fun refreshConfig() {
        if (tokenStore.read() == null) return
        ensureUser()
    }

    // ------------------------------------------------------------------
    // Purchases
    // ------------------------------------------------------------------

    /**
     * Upload one or more purchase receipts. Idempotent on transaction id —
     * re-uploading the same receipt is safe.
     *
     * On Android each receipt string is the JSON envelope produced by the
     * Play Billing connector (`platform: "google_play"`, purchaseToken,
     * originalJson, signature, …), which the server verifies with the Play
     * Developer API. The answer is HTTP 200 per processed upload; whether
     * each receipt was applied is in `applied[].ok` — check it, as
     * `PlayBillingConnector` does, before treating a purchase as granted.
     */
    suspend fun applyReceipts(receipts: List<String>): ApplyResult {
        guardTransactionsAllowed("applyReceipts")
        if (receipts.isEmpty()) {
            throw SalesError.InvalidState("applyReceipts called with empty receipts")
        }
        val session = sessionSnapshot()
        val respJson = request(
            SalesConfig.Endpoint.APPLY_PURCHASES,
            method = "POST",
            body = JSONObject().put("receipts", JSONArray(receipts)),
            attachUserToken = true,
            session = session,
        )
        val resp = ApplyResult.fromJson(respJson)
        resp.user?.let { u -> writeIfCurrent(session.epoch, "a receipt upload") { _currentUser = u } }
        return resp
    }

    /** Convenience for the common single-receipt case. */
    suspend fun applyReceipt(receipt: String): ApplyResult = applyReceipts(listOf(receipt))

    /**
     * Fetch the current subscription state. Cheap source of truth for
     * "is this user paid right now?" — performs lazy server-side expiry.
     */
    suspend fun currentSubscription(): CurrentSubscriptionResponse {
        guardTransactionsAllowed("currentSubscription")
        val resp = request(
            SalesConfig.Endpoint.CURRENT_SUBSCRIPTION,
            method = "GET",
            body = null,
            attachUserToken = true,
        )
        return CurrentSubscriptionResponse.fromJson(resp)
    }

    // ------------------------------------------------------------------
    // Credits
    // ------------------------------------------------------------------

    /**
     * Debit [amount] credits. Throws [SalesError.Http] with
     * `code == "insufficient_credits"` (402) when the spendable balance is
     * too low — surface a paywall in that branch. Note the user may still
     * have `locked` credits on a drip schedule; re-fetch the user (or check
     * `credits.nextUnlockAt`) to show "more credits unlock at <time>"
     * instead of a bare paywall.
     *
     * Returns the full post-spend [Credits] state (spendable balance plus
     * any locked drip pool).
     *
     * Pass an [idempotencyKey] unique to the intended charge to make retries
     * safe: if a spend times out and you re-send it with the same key, the
     * server recognizes the replay and does NOT debit again (it returns the
     * balance from the single original debit). Without a key, every call
     * that reaches the server debits.
     */
    suspend fun spendCredits(amount: Int, reason: String, idempotencyKey: String? = null): Credits {
        guardTransactionsAllowed("spendCredits")
        val body = JSONObject().apply {
            put("amount", amount)
            put("reason", reason)
            idempotencyKey?.let { put("idempotencyKey", it) }
        }
        val session = sessionSnapshot()
        val resp = request(
            SalesConfig.Endpoint.SPEND_CREDITS,
            method = "POST",
            body = body,
            attachUserToken = true,
            session = session,
        )
        val credits = Credits.fromJson(resp)
        writeIfCurrent(session.epoch, "a spendCredits") {
            _currentUser = _currentUser?.copy(credits = credits)
        }
        return credits
    }

    // ------------------------------------------------------------------
    // Retention rewards
    // ------------------------------------------------------------------

    /**
     * Claim today's retention reward (daily login credits / streak),
     * as configured in the admin's App settings → Retention rewards.
     *
     * Call it wherever fits your UX — on app open for an automatic grant,
     * or behind a "Claim" button. The server enforces one claim per UTC
     * day, audience eligibility, and the streak rules, so calling it
     * repeatedly is safe.
     *
     * Check [retentionStatus] (refreshed on every [ensureUser]) to badge
     * your claim UI before calling.
     *
     * Errors ([SalesError.Http], branch on `code`):
     *   - `"already_claimed"` (409) — claimed today; `retentionStatus.nextClaimAt` says when.
     *   - `"not_eligible"`    (403) — user outside the configured audience.
     *   - `"rewards_disabled"`(404) — feature off for this app.
     */
    suspend fun claimReward(): RetentionClaimResult {
        guardTransactionsAllowed("claimReward")
        val token = config.tokens.claimReward
        if (token.isNullOrEmpty()) {
            throw SalesError.InvalidState(
                "claimReward token not configured — regenerate SalesCentral.json from the admin's SDK config card",
            )
        }
        val session = sessionSnapshot()
        val resp = request(
            SalesConfig.Endpoint.CLAIM_REWARD,
            method = "POST",
            body = null,
            attachUserToken = true,
            session = session,
        )
        val result = RetentionClaimResult.fromJson(resp)
        writeIfCurrent(session.epoch, "a claimReward") {
            result.retention?.let { _retentionStatus = it }
            _currentUser = _currentUser?.copy(credits = result.credits)
        }
        SalesLog.info(
            SalesLog.Category.SDK,
            "claimReward — +${result.granted.total} credits (day ${result.granted.streakDay})",
        )
        return result
    }

    // ------------------------------------------------------------------
    // Promo codes
    // ------------------------------------------------------------------

    /**
     * 1.7.0: whether promo codes can be redeemed from this build — the config carries the
     * `redeemPromoCode` token and the server does not run this platform analytics-only. Apps show
     * their "Redeem code" entry only when this is true.
     */
    val isPromoCodeRedemptionAvailable: Boolean
        get() = !config.tokens.redeemPromoCode.isNullOrEmpty() && !serverAnalyticsOnly

    /**
     * 1.7.0: redeem a promo code for the current user. Every business outcome — invalid, expired,
     * used up, already redeemed, already premium, too many attempts, not eligible — is a
     * [PromoRedemptionResult.Rejected]; transport and server failures throw [SalesError]. On
     * success the cached user is replaced with the server's (premium and credits include the reward).
     *
     * Codes are free: never sell codes that unlock paid content (Google Play billing rules).
     */
    suspend fun redeemPromoCode(code: String): PromoRedemptionResult {
        guardTransactionsAllowed("redeemPromoCode")
        if (config.tokens.redeemPromoCode.isNullOrEmpty()) {
            throw SalesError.InvalidState(
                "redeemPromoCode token not configured — regenerate SalesCentral.json from the admin's SDK config card",
            )
        }
        val body = JSONObject().put("code", normalisePromoCode(code))
        val session = sessionSnapshot()
        val resp = request(
            SalesConfig.Endpoint.REDEEM_PROMO_CODE,
            method = "POST",
            body = body,
            attachUserToken = true,
            session = session,
        )
        val result = PromoRedemptionResult.fromJson(resp)
        if (result is PromoRedemptionResult.Redeemed && result.user != null) {
            writeIfCurrent(session.epoch, "a promo redemption") { _currentUser = result.user }
        }
        SalesLog.info(
            SalesLog.Category.SDK,
            when (result) {
                is PromoRedemptionResult.Redeemed -> "redeemPromoCode — +${result.redemption.credits} credits"
                is PromoRedemptionResult.Rejected -> "redeemPromoCode — rejected: ${result.rawReason}"
            },
        )
        return result
    }

    // ------------------------------------------------------------------
    // Account link
    // ------------------------------------------------------------------

    /** Whether the config carries the `linkAccount` token. */
    val isAccountLinkAvailable: Boolean get() = !config.tokens.linkAccount.isNullOrEmpty()

    /**
     * Link the phone's Firebase account (by its ID token) so FreeKassa purchases made on the web
     * for the whole account reach the phone. When the server answers `switched: true` with a
     * `token`, the phone adopts the account holder's session: the token is stored, the user
     * replaced, and one bundle refresh brings the holder's products, paywalls and web checkout.
     * A failure of that refresh is logged; the switch stands. The adopted session is marked as
     * linked: should a re-mint or a 401 later replace it with this install's own, the SDK emits
     * [SalesCentral.sessionReplaced] so the app links again.
     *
     * Errors surface as [SalesError.Http] with the server's code (`invalid_firebase_token` 401,
     * `not_android` 403, `sandbox_mismatch` 409, `not_configured` 503, ...) and never wipe the
     * session. The returned result never carries the JWT; neither does a log line.
     */
    suspend fun linkAccount(firebaseIdToken: String): LinkAccountResult {
        if (config.tokens.linkAccount.isNullOrEmpty()) {
            throw SalesError.InvalidState(
                "linkAccount token not configured — regenerate SalesCentral.json from the admin's SDK config card",
            )
        }
        if (tokenStore.read() == null) {
            throw SalesError.InvalidState("no user token — call ensureUser first")
        }
        val resp = request(
            SalesConfig.Endpoint.LINK_ACCOUNT,
            method = "POST",
            body = JSONObject().put("firebaseIdToken", firebaseIdToken),
            attachUserToken = true,
        )
        val switched = resp.optBoolean("switched", false)
        val user = resp.optJSONObject("user")?.let { SalesUser.fromJson(it) }
            ?: throw SalesError.Decoding("linkAccount response: missing 'user'")
        if (switched) {
            val token = JsonUtil.optString(resp, "token")
                ?: throw SalesError.Decoding("linkAccount response: switched without 'token'")
            // Token, user and epoch change together: from here every request sent before the
            // switch is stale (see [sessionEpoch]).
            synchronized(lock) {
                tokenStore.write(token)
                setLinkedSession(true)
                _currentUser = user
                sessionEpoch++
            }
            SalesLog.info(SalesLog.Category.SDK, "linkAccount — switched to the account holder's session (user=${user.id})")
            try {
                ensureUser()
            } catch (e: CancellationException) {
                throw e // the switch stands; a cancelled caller stops here
            } catch (e: Exception) {
                SalesLog.warn(SalesLog.Category.SDK, "linkAccount — bundle refresh after the switch failed: ${e.message}")
            }
        } else {
            SalesLog.info(SalesLog.Category.SDK, "linkAccount — linked, session unchanged")
        }
        return LinkAccountResult(switched = switched, user = if (switched) currentUser ?: user else user)
    }

    // ------------------------------------------------------------------
    // Web subscription (FreeKassa) — cancel and resume
    // ------------------------------------------------------------------

    /**
     * Stop the renewal of the account's FreeKassa subscription. An `active` one becomes `cancelled`
     * (access until [WebSubscription.expiresAt]); one in `billing_retry` keeps that status with
     * [WebSubscription.isAutoRenewing] false. `404 no_subscription` when there is none, as
     * [SalesError.Http]. Session state is untouched; re-read [currentSubscription] for the new state.
     */
    suspend fun cancelWebSubscription(): WebSubscription =
        changeWebSubscription(SalesConfig.Endpoint.WEB_SUBSCRIPTION_CANCEL, "cancelWebSubscription")

    /**
     * Turn renewal back on: a `cancelled` subscription before its [WebSubscription.expiresAt], or a
     * `billing_retry` one with auto-renew off before its grace ends, with fewer than 3 failed charges.
     * `404 no_subscription`, `409 not_resumable` as [SalesError.Http].
     */
    suspend fun resumeWebSubscription(): WebSubscription =
        changeWebSubscription(SalesConfig.Endpoint.WEB_SUBSCRIPTION_RESUME, "resumeWebSubscription")

    private suspend fun changeWebSubscription(endpoint: SalesConfig.Endpoint, operation: String): WebSubscription {
        guardTransactionsAllowed(operation)
        val token = when (endpoint) {
            SalesConfig.Endpoint.WEB_SUBSCRIPTION_CANCEL -> config.tokens.webSubscriptionCancel
            else -> config.tokens.webSubscriptionResume
        }
        if (token.isNullOrEmpty()) {
            throw SalesError.InvalidState(
                "$operation token not configured — regenerate SalesCentral.json from the admin's SDK config card",
            )
        }
        if (tokenStore.read() == null) {
            throw SalesError.InvalidState("no user token — call ensureUser first")
        }
        val resp = request(endpoint, method = "POST", body = JSONObject(), attachUserToken = true)
        val sub = resp.optJSONObject("subscription")
            ?: throw SalesError.Decoding("$operation response: missing 'subscription'")
        return WebSubscription.fromJson(sub)
    }

    // ------------------------------------------------------------------
    // Engagement — analytics outbox
    // ------------------------------------------------------------------

    /**
     * See [Outbox]. Every analytics call below only APPENDS here and returns;
     * the drain coroutine on [outboxScope] performs all sends. Port of the
     * Swift SDK's outbox (1.3.1+) with one deliberate difference: on iOS a
     * call still sends directly when nothing is queued, here NOTHING ever
     * touches the network on the caller's path.
     */
    private val outbox = Outbox()

    /** Serialises flush passes so exactly one drain is ever in flight. */
    private val flushMutex = Mutex()

    /**
     * Coalesced "a flush was requested" flag. Many enqueues while a pass is
     * running collapse into one extra pass after it — never one per item.
     */
    private val flushRequested = AtomicBoolean(false)

    /** Single-flight latch for the drainer coroutine spawned by [requestFlush]. */
    private val drainerRunning = AtomicBoolean(false)

    /**
     * Watches connectivity while the outbox is non-empty (a fresh instance
     * per backlog; stopped once drained). Null on a context-less client
     * (unit tests) — there is no reconnect trigger there.
     */
    private var outboxReconnectMonitor: ReconnectMonitor? = null

    /**
     * Creates the connectivity watcher [startOutboxReconnectMonitorIfNeeded]
     * starts. `internal var` rather than a constructor parameter: the
     * primary constructor is public SDK API (JitPack consumers construct
     * [SalesClient] directly per its class doc), and a public constructor
     * cannot accept a parameter typed with the SDK-internal
     * [ReconnectMonitor] — Kotlin's `EXPOSED_PARAMETER_TYPE` check rejects
     * it. Tests in this module set this directly to inject a fake.
     */
    internal var networkMonitorFactory: (Context) -> ReconnectMonitor = { ctx -> NetworkMonitor(ctx) }

    /** Number of analytics items queued and not yet acknowledged by the server. */
    val pendingAnalyticsCount: Int get() = outbox.count

    // Registered event ("super") properties -----------------------------

    /**
     * Merge these into the registered set (existing keys updated, new keys
     * added). Attached to every event [track] / [trackBatch] queues from now
     * on, so a persistent trait (`"plan" to "premium"`, say) segments event
     * analytics without being passed at each call site. Per-call properties
     * win on a key collision. In-memory only — re-register each launch.
     *
     * Values take the same shapes as [track]'s `properties` (String / Number
     * / Boolean / List / Map, or a [SalesPropertyValue]); a null value rides
     * as JSON null exactly like a null per-call property — use
     * [removeEventProperty] to stop attaching a key.
     */
    fun setEventProperties(properties: Map<String, Any?>) {
        if (properties.isEmpty()) return
        synchronized(lock) { _superProperties = _superProperties + properties }
    }

    /** Register (or update) a single event property. See [setEventProperties]. */
    fun setEventProperty(key: String, value: Any?) {
        synchronized(lock) { _superProperties = _superProperties + (key to value) }
    }

    /** Stop attaching [key] to future events. */
    fun removeEventProperty(key: String) {
        synchronized(lock) { _superProperties = _superProperties - key }
    }

    /** Drop all registered event properties. */
    fun clearEventProperties() {
        synchronized(lock) { _superProperties = emptyMap() }
    }

    /**
     * Registered super properties + per-call properties, per-call winning on
     * a key collision. Snapshotted at enqueue time so the merged set rides
     * with the event even if it waits in the outbox and flushes later.
     */
    private fun mergedEventProperties(perCall: Map<String, Any?>): Map<String, Any?> {
        val registered = synchronized(lock) { _superProperties }
        if (registered.isEmpty()) return perCall
        return registered + perCall
    }

    /**
     * Record a finished foreground session. The SDK's [SessionTracker]
     * calls this for you on app lifecycle events.
     *
     * Enqueue-only: the session is queued in the in-memory outbox with the
     * timestamps you pass and sent by the SDK's drain coroutine once a user
     * token exists and the network cooperates. Never throws, never blocks.
     */
    fun recordSession(start: Instant, end: Instant, durationSec: Int? = null) {
        enqueue(listOf(OutboxItem.Session(start, end, durationSec)))
    }

    /**
     * Log a single custom event. Never throws, never blocks: the event is
     * appended to the in-memory outbox (cap 500, oldest dropped on overflow)
     * stamped with [occurredAt] — by default the moment of THIS call, not the
     * moment it is eventually sent — and the SDK's drain coroutine delivers
     * it once a user token exists and the network cooperates. Permanent
     * rejections are dropped with a warning. Await [flush] if you need to
     * know the delivery outcome.
     *
     * Property values may be String / Number / Boolean / List / Map. Any
     * registered event properties ([setEventProperties]) are merged in at
     * this call, [properties] winning on a key collision.
     */
    fun track(
        name: String,
        properties: Map<String, Any?> = emptyMap(),
        occurredAt: Instant = Instant.now(clock),
    ) {
        enqueue(listOf(OutboxItem.Event(name, mergedEventProperties(properties), occurredAt)))
    }

    /**
     * One analytics event for [trackBatch]. [occurredAt] defaults to the
     * moment the value is constructed, so buffering a batch app-side before
     * calling [trackBatch] does not skew timestamps.
     */
    data class SalesEvent(
        val name: String,
        val properties: Map<String, Any?> = emptyMap(),
        val occurredAt: Instant = Instant.now(),
    )

    /**
     * Log multiple events at once. Same queueing behaviour as [track]; each
     * event keeps its own [SalesEvent.occurredAt]. Any number of events —
     * the outbox chunks them at 50 per request on the wire (the server's
     * MAX_BATCH), so nothing is truncated.
     */
    fun trackBatch(events: List<SalesEvent>) {
        if (events.isEmpty()) return
        enqueue(events.map { OutboxItem.Event(it.name, mergedEventProperties(it.properties), it.occurredAt) })
    }

    /**
     * Drain the outbox now and report what happened. The SDK flushes on its
     * own — after a user is established, on network reconnect, and on every
     * enqueue — so production code never needs this; it exists so a caller
     * (or a test) can AWAIT delivery. Serialised with the automatic drain:
     * when this returns, every item queued before the call has been either
     * acknowledged by the server, dropped as permanently rejected, or is
     * still queued behind the retryable failure the result names.
     */
    suspend fun flush(): FlushResult = flushMutex.withLock { drainPass() }

    /**
     * Append-only: never touches [outboxReconnectMonitor] or any
     * `ConnectivityManager` API. The reconnect monitor is started from
     * [drainPass] instead, only once a pass actually hits a retryable
     * failure — otherwise every `track()` in steady state (a working
     * transport, items draining as fast as they're queued) would perform a
     * `registerDefaultNetworkCallback` binder call on the CALLER's thread
     * (the main thread for `SessionTracker.background()`), immediately
     * undone by the next drain pass.
     */
    private fun enqueue(items: List<OutboxItem>) {
        val dropped = outbox.append(items)
        if (dropped > 0) {
            SalesLog.warn(SalesLog.Category.OUTBOX, "outbox over cap — dropped $dropped oldest item(s)")
        }
        SalesLog.info(SalesLog.Category.OUTBOX, "queued ${describe(items)} — ${outbox.count} pending")
        requestFlush()
    }

    /**
     * Ask the drainer to run a pass. Cheap and thread-safe: sets the
     * coalescing flag and spawns the drainer coroutine only if none is
     * running; a running one loops again after its current pass.
     */
    private fun requestFlush() {
        flushRequested.set(true)
        launchDrainerIfIdle()
    }

    private fun launchDrainerIfIdle() {
        if (!drainerRunning.compareAndSet(false, true)) return
        outboxScope.launch {
            try {
                while (flushRequested.getAndSet(false)) {
                    try {
                        flush()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        // Analytics must never take the process down.
                        SalesLog.error(SalesLog.Category.OUTBOX, "flush pass crashed: $t")
                    }
                }
            } finally {
                drainerRunning.set(false)
            }
            // A request that landed between the loop's last getAndSet(false)
            // and drainerRunning.set(false) would otherwise be stranded.
            if (flushRequested.get()) launchDrainerIfIdle()
        }
    }

    /**
     * One FIFO pass. Must be called with [flushMutex] held. Stops early on a
     * retryable failure (the failed batch requeues at the FRONT, so order is
     * preserved ahead of anything appended meanwhile) or when no user token
     * exists yet — no doomed 401 round-trips.
     */
    private suspend fun drainPass(): FlushResult {
        if (outbox.isEmpty) return FlushResult.NothingToSend
        if (tokenStore.read() == null) {
            SalesLog.debug(SalesLog.Category.OUTBOX, "flush skipped — no user token yet (${outbox.count} pending)")
            startOutboxReconnectMonitorIfNeeded()
            return FlushResult.Retryable("no user token yet")
        }
        SalesLog.info(SalesLog.Category.OUTBOX, "flushing ${outbox.count} queued item(s)")
        var delivered = 0
        var lastPermanent: String? = null
        while (true) {
            // Items are REMOVED from the queue while their request is in
            // flight and put back at the front if it fails retryably — the
            // server's 2xx is the only thing that ever lets them go for good
            // (ack-before-remove for everything short of a process kill).
            val batch = outbox.drainNext() ?: break
            try {
                sendBatch(batch)
                delivered += batch.items.size
                SalesLog.info(
                    SalesLog.Category.OUTBOX,
                    "delivered ${describe(batch.items)} — ${outbox.count} remaining",
                )
            } catch (e: CancellationException) {
                outbox.requeue(batch)
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                if (isRetryableForOutbox(e)) {
                    // Known narrow race (same as iOS): clearUser() during this
                    // await wipes the outbox, and this requeue can resurrect
                    // the abandoned identity's batch. Distinguishing that from
                    // a mid-flight 401 token-clear (whose items MUST stay
                    // queued) needs an identity generation counter — accepted
                    // for analytics-grade data.
                    val dropped = outbox.requeue(batch)
                    if (dropped > 0) {
                        SalesLog.warn(
                            SalesLog.Category.OUTBOX,
                            "outbox over cap during requeue — dropped $dropped oldest item(s)",
                        )
                    }
                    SalesLog.warn(
                        SalesLog.Category.OUTBOX,
                        "flush stopped — retryable failure, ${outbox.count} item(s) kept: $reason",
                    )
                    startOutboxReconnectMonitorIfNeeded()
                    return FlushResult.Retryable(reason)
                }
                lastPermanent = reason
                SalesLog.warn(
                    SalesLog.Category.OUTBOX,
                    "dropped ${batch.items.size} item(s) — permanent rejection: $reason",
                )
            }
        }
        stopOutboxReconnectMonitorIfDrained()
        return when {
            delivered > 0 || lastPermanent == null -> FlushResult.Delivered(delivered)
            else -> FlushResult.Permanent(lastPermanent)
        }
    }

    /**
     * Errors worth retrying later: transport failures, server errors, and
     * auth losses that a future ensureUser() repairs (the 401 handling in
     * [request] has already wiped the token, so the next pass waits for a
     * new one instead of looping). Everything else (validation-class 4xx)
     * is permanent — retrying can never succeed.
     */
    private fun isRetryableForOutbox(e: Exception): Boolean = when (e) {
        is SalesError.Network -> true
        is SalesError.Http -> e.status >= 500 || e.status == 401
        else -> false
    }

    /**
     * Send one drained unit. A 2xx whose body fails to decode is SUCCESS
     * for queue purposes — the server recorded it; never retry it.
     */
    private suspend fun sendBatch(batch: OutboxBatch) {
        try {
            when (batch) {
                is OutboxBatch.Events -> request(
                    SalesConfig.Endpoint.RECORD_EVENT,
                    method = "POST",
                    body = eventsBody(batch.events),
                    attachUserToken = true,
                )
                is OutboxBatch.Session -> request(
                    SalesConfig.Endpoint.RECORD_SESSION,
                    method = "POST",
                    body = sessionBody(batch.session),
                    attachUserToken = true,
                )
            }
        } catch (e: SalesError.Decoding) {
            SalesLog.warn(SalesLog.Category.OUTBOX, "2xx response failed to decode (${e.message}) — treating as sent")
        }
    }

    /**
     * Wire shape shared by single and multi-event sends — the events
     * endpoint accepts the batch form for one event too, and each element
     * carries its own `occurredAt` (`eventController.js`: `{ name,
     * properties?, occurredAt? }` per event).
     */
    private fun eventsBody(events: List<OutboxItem.Event>): JSONObject = JSONObject().put(
        "events",
        JSONArray().apply {
            for (e in events) {
                put(
                    JSONObject().apply {
                        put("name", e.name)
                        put("properties", JsonUtil.toJsonValue(e.properties))
                        put("occurredAt", JsonUtil.formatDate(e.occurredAt))
                    },
                )
            }
        },
    )

    private fun sessionBody(session: OutboxItem.Session): JSONObject = JSONObject().apply {
        put("startedAt", JsonUtil.formatDate(session.start))
        put("endedAt", JsonUtil.formatDate(session.end))
        session.durationSec?.let { put("durationSec", it) }
    }

    private fun describe(items: List<OutboxItem>): String {
        val first = items.firstOrNull() ?: return "0 item(s)"
        val head = when (first) {
            is OutboxItem.Event -> "event '${first.name}' occurredAt=${JsonUtil.formatDate(first.occurredAt)}"
            is OutboxItem.Session ->
                "session ${JsonUtil.formatDate(first.start)}→${JsonUtil.formatDate(first.end)}"
        }
        return if (items.size == 1) head else "${items.size} item(s) starting with $head"
    }

    /**
     * Called only from [drainPass], only when a pass is about to return
     * [FlushResult.Retryable] — never from [enqueue]. A working transport
     * therefore never touches this: the monitor exists purely to resume a
     * BACKLOGGED drain on reconnect, so it has nothing to do until a pass
     * has actually failed retryably. Idempotent (a monitor already running
     * for this backlog episode is left alone) and a no-op on a context-less
     * client (unit tests) since there is no reconnect trigger there.
     */
    private fun startOutboxReconnectMonitorIfNeeded() {
        val context = androidContext ?: return
        val m = synchronized(lock) {
            if (outboxReconnectMonitor != null || outbox.isEmpty) return
            networkMonitorFactory(context).also { outboxReconnectMonitor = it }
        }
        // Registering while already online fires immediately — one bounded
        // extra flush attempt, coalesced by requestFlush. (Registered outside
        // `lock`: it is a binder call.)
        m.onReconnect = { requestFlush() }
        m.start()
        SalesLog.debug(SalesLog.Category.OUTBOX, "reconnect monitor started")
    }

    private fun stopOutboxReconnectMonitorIfDrained() {
        val m = synchronized(lock) {
            if (!outbox.isEmpty) return
            outboxReconnectMonitor?.also { outboxReconnectMonitor = null }
        } ?: return
        m.stop()
        SalesLog.debug(SalesLog.Category.OUTBOX, "reconnect monitor stopped — outbox drained")
    }

    /** Facade teardown hook ([SalesCentral.reset]): release the connectivity callback. */
    internal fun shutdownOutbox() {
        val m = synchronized(lock) { outboxReconnectMonitor?.also { outboxReconnectMonitor = null } }
        m?.stop()
    }

    // ==================================================================
    // HTTP plumbing (private)
    // ==================================================================

    private class ApiError(val error: String, val message: String?, val retention: RetentionStatus?)

    private fun parseApiError(body: ByteArray, status: Int): ApiError = try {
        val o = JSONObject(body.decodeToString())
        ApiError(
            error = o.optString("error", "unknown").ifEmpty { "unknown" },
            message = JsonUtil.optString(o, "message"),
            // Some error responses carry fresh state the app should keep —
            // e.g. a 409 already_claimed bundles the retention status (with
            // nextClaimAt) so the UI can say "come back at X" without another
            // round trip.
            retention = o.optJSONObject("retention")?.let { RetentionStatus.fromJson(it) },
        )
    } catch (_: Exception) {
        ApiError("http_$status", null, null)
    }

    /**
     * Endpoints that must carry a hardware assertion. Mirrors the server's
     * ENDPOINT_META `assert` flags — keep the two lists in sync.
     */
    private val assertedEndpoints = setOf(
        SalesConfig.Endpoint.CREATE_OR_FETCH_USER,
        SalesConfig.Endpoint.RESTORE_USER,
        SalesConfig.Endpoint.APPLY_PURCHASES,
        SalesConfig.Endpoint.SPEND_CREDITS,
        SalesConfig.Endpoint.CLAIM_REWARD,
        SalesConfig.Endpoint.REDEEM_PROMO_CODE,
        SalesConfig.Endpoint.LINK_ACCOUNT,
        SalesConfig.Endpoint.WEB_SUBSCRIPTION_CANCEL,
        SalesConfig.Endpoint.WEB_SUBSCRIPTION_RESUME,
    )

    /**
     * 401 codes that are about the request's own credential, not the user session — they must not
     * wipe the token. Not part of [attestErrorCodes], which also drives `isIntegrityRefusal`.
     * `invalid_firebase_token` (linkAccount): an ID token that expired in flight or a skewed
     * clock; wiping would make the tokenless re-mint resolve the install's clientId to the
     * phone's original user and drop a holder the phone had switched to.
     */
    private val sessionKeepingErrorCodes = setOf("invalid_firebase_token")

    /**
     * 401 codes that mean "your attest proof was bad", NOT "your user token
     * is bad" — these must not wipe the stored user session.
     */
    private val attestErrorCodes = setOf(
        "attestation_required", "unknown_attest_key", "invalid_challenge",
        "invalid_assertion", "assertion_replay", "attest_config_missing",
    )

    /**
     * Coalesces concurrent first-launch attest flows so only one key is
     * generated + registered (the analog of the actor-isolated in-flight
     * Task on iOS).
     */
    private val attestMutex = Mutex()
    private var attestInFlight: CompletableDeferred<String>? = null

    /** One-time flag so the unattested warning logs once per process. */
    @Volatile
    private var warnedUnattested = false

    /**
     * What the server last advertised about Play Integrity in a challenge
     * (1.6.0): seconds it trusts a verified device for calls signed by that
     * device's key (`0` = a token on every call), or null = a server that does
     * not speak the protocol — no `playIntegrity` at all, or one older than
     * [INTEGRITY_PROTOCOL] (1.5.0's unsigned trust, which servers no longer
     * honour). Seeded from the token store so a relaunch goes trust-first at
     * once; refreshed by every challenge — i.e. before every token or
     * signature this SDK produces.
     */
    @Volatile
    private var serverIntegrityTrust: Int? = tokenStore.readServerIntegrityTrust()

    /** The platform could not create a device key in this process: stop trying (no re-registration loop). */
    @Volatile
    private var deviceKeyUnavailable = false

    /**
     * This device's own SDK state (1.6.2): the Keystore retry date and the
     * device key's failure count, in the no-backup directory so a backup
     * restored onto another phone carries none of it ([DeviceLocalStore]).
     * In memory when there is no Context; tests set their own.
     */
    internal var deviceLocal: DeviceLocalStore =
        androidContext?.noBackupFilesDir?.let { FileDeviceLocalStore(java.io.File(it, DEVICE_LOCAL_FILE)) }
            ?: InMemoryDeviceLocalStore()

    /**
     * May the SDK try to create a device key now? Not after a failure in this
     * process, nor within [DEVICE_KEY_RETRY_MS] of a failure in an earlier one
     * on this device (1.6.1; kept off backups since 1.6.2, [deviceLocal]): a
     * broken Keystore would otherwise cost a registration (about two tokens)
     * at every launch.
     */
    private fun deviceKeysAllowed(): Boolean =
        !deviceKeyUnavailable && (deviceLocal.getLong(DL_RETRY_AT) ?: 0L) <= clock.millis()

    private fun noteDeviceKey(created: Boolean) {
        if (created) {
            if (deviceLocal.getLong(DL_RETRY_AT) != null) deviceLocal.put(mapOf(DL_RETRY_AT to null))
        } else {
            deviceKeyUnavailable = true
            deviceLocal.put(mapOf(DL_RETRY_AT to clock.millis() + DEVICE_KEY_RETRY_MS))
        }
    }

    /**
     * The Keystore failed to read or use [keyId]'s device key (1.6.2). Usually
     * transient — the call fails, the key is kept — but some OS updates leave a
     * key whose alias is there and whose key blob is not usable, for good, and
     * keeping that key would fail every asserted call forever. So after
     * [DEVICE_KEY_LOST_AFTER_FAILURES] consecutive failures spanning at least
     * [DEVICE_KEY_LOST_AFTER_MS] — counted on this device, across launches —
     * the key counts as lost. True = discard it and register a new one (one
     * verdict).
     */
    private fun deviceKeyFailedForGood(keyId: String): Boolean {
        val now = clock.millis()
        val same = deviceLocal.getString(DL_FAILING_KEY) == keyId
        val count = (if (same) deviceLocal.getLong(DL_FAILURES) ?: 0L else 0L) + 1
        val since = if (same) deviceLocal.getLong(DL_FAILING_SINCE) ?: now else now
        deviceLocal.put(mapOf(DL_FAILING_KEY to keyId, DL_FAILURES to count, DL_FAILING_SINCE to since))
        return count >= DEVICE_KEY_LOST_AFTER_FAILURES && now - since >= DEVICE_KEY_LOST_AFTER_MS
    }

    /** The device key signed: whatever failed before was transient. */
    private fun clearDeviceKeyFailures() {
        if (deviceLocal.getString(DL_FAILING_KEY) != null) {
            deviceLocal.put(mapOf(DL_FAILING_KEY to null, DL_FAILURES to null, DL_FAILING_SINCE to null))
        }
    }

    /** What the Keystore says about a key's device key right now (1.6.1). */
    private sealed class DeviceKeyState {
        object Present : DeviceKeyState()
        /** Not there: a key from SDK ≤1.5, or one the Keystore lost. */
        object Missing : DeviceKeyState()
        /** The Keystore could not tell (busy, an IPC failure): NOT a lost key. */
        class Unreadable(val cause: Exception) : DeviceKeyState()
    }

    private suspend fun deviceKeyState(keyId: String): DeviceKeyState = try {
        if (attestService.deviceKeyPublic(keyId) != null) DeviceKeyState.Present else DeviceKeyState.Missing
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DeviceKeyState.Unreadable(e)
    }

    /** A Keystore failure that a later call may not meet: the call fails, the key stays. */
    private fun keystoreError(e: Exception): SalesError {
        SalesLog.warn(SalesLog.Category.SDK, "Android Keystore unavailable right now (${e.javaClass.simpleName}: ${e.message}) — keeping the device key")
        return SalesError.Network("android_keystore: ${e.javaClass.simpleName}: ${e.message}")
    }

    /**
     * Drop [keyId] — the server no longer knows it, or its device key is gone —
     * and delete its device key from the Keystore with it (1.6.1: replaced keys
     * used to stay behind as orphans).
     */
    private suspend fun discardAttestKey(keyId: String) {
        if (tokenStore.readAttestKeyId() == keyId) tokenStore.clearAttestKeyId()
        if (deviceLocal.getString(DL_FAILING_KEY) == keyId) clearDeviceKeyFailures()
        attestService.deleteDeviceKey(keyId)
    }

    /**
     * A Keystore that could not read [keyId]'s device key right now: fail the
     * call and keep the key — unless it has kept failing long enough to count
     * as lost ([deviceKeyFailedForGood]), which is [AttestKeyInvalidatedException]:
     * the caller discards the key and registers a new one.
     */
    private fun unreadableDeviceKey(keyId: String, cause: Exception): Exception =
        if (deviceKeyFailedForGood(keyId)) {
            SalesLog.warn(SalesLog.Category.SDK, "the device key stayed unusable ($DEVICE_KEY_LOST_AFTER_FAILURES+ failures over ${DEVICE_KEY_LOST_AFTER_MS / 60_000} min: ${cause.javaClass.simpleName}) — registering a new key")
            AttestKeyInvalidatedException("the device key for $keyId stayed unusable", cause)
        } else {
            keystoreError(cause)
        }

    private suspend fun fetchAttestChallenge(): String {
        val resp = request(
            SalesConfig.Endpoint.ATTEST_CHALLENGE,
            method = "POST",
            body = null,
            attachUserToken = false,
        )
        absorbIntegrityAdvertisement(resp)
        return resp.optString("challenge", "")
    }

    /** `playIntegrity: { trustSeconds, version }` — the protocol only from [INTEGRITY_PROTOCOL] on. */
    private fun absorbIntegrityAdvertisement(resp: JSONObject) {
        val ad = resp.optJSONObject("playIntegrity")
        val seconds = if (ad != null && ad.optInt("version", 1) >= INTEGRITY_PROTOCOL) ad.optInt("trustSeconds", 0).coerceAtLeast(0) else null
        if (seconds != serverIntegrityTrust) {
            serverIntegrityTrust = seconds
            tokenStore.writeServerIntegrityTrust(seconds)
            SalesLog.debug(SalesLog.Category.SDK, "Play Integrity trust advertised by the server: ${seconds?.let { "${it}s" } ?: "none"}")
        }
    }

    /**
     * First-launch flow: generate a hardware key, have the platform attest
     * it, register it with the server, persist the keyId. Subsequent calls
     * return the stored keyId. Concurrent first-time callers share a single
     * in-flight attempt so only one key is ever generated and registered.
     */
    private suspend fun ensureAttestedKeyId(): String {
        tokenStore.readAttestKeyId()?.let { return it }
        val (deferred, isOwner) = attestMutex.withLock {
            attestInFlight?.let { it to false } ?: run {
                val d = CompletableDeferred<String>()
                attestInFlight = d
                d to true
            }
        }
        if (!isOwner) return deferred.await()
        try {
            if (!attestService.isSupported) throw SalesError.AttestUnsupported()
            val keyId = performFirstAttest()
            deferred.complete(keyId)
            return keyId
        } catch (e: Exception) {
            deferred.completeExceptionally(e)
            throw e
        } finally {
            // Clear on success AND failure so a later call can retry.
            attestMutex.withLock { attestInFlight = null }
        }
    }

    /**
     * Generate a hardware key, have the platform attest it, register it
     * with the server, and persist the keyId. Since 1.6.0, for a server that
     * speaks the protocol, also a DEVICE KEY (Android Keystore) bound into the
     * registration's verdict: nonce = SHA256(challenge ‖ SHA256(SPKI)). An
     * older server would not expect the key in the nonce and refuse the
     * registration, so it gets none.
     */
    private suspend fun performFirstAttest(): String {
        val keyId = attestService.generateKey()
        val challenge = fetchAttestChallenge()
        val challengeData = Base64Url.decode(challenge)
            ?: throw SalesError.InvalidState("server challenge was not base64url")
        val deviceKey = if (serverIntegrityTrust != null && attestService.supportsDeviceKey && deviceKeysAllowed()) {
            attestService.createDeviceKey(keyId).also { noteDeviceKey(created = it != null) }
        } else {
            null
        }
        try {
            val attestation = attestService.attestKey(keyId, sha256(if (deviceKey != null) challengeData + sha256(deviceKey) else challengeData))
            request(
                SalesConfig.Endpoint.ATTEST_KEY,
                method = "POST",
                body = JSONObject().apply {
                    put("keyId", keyId)
                    put("attestation", Base64Url.encodeStandard(attestation))
                    put("challenge", challenge)
                    // Tells the server which verifier to use (Play Integrity vs
                    // the Apple default).
                    attestService.platform?.let { put("platform", it) }
                    deviceKey?.let { put("publicKey", Base64Url.encodeStandard(it)) }
                },
                attachUserToken = false,
            )
        } catch (e: Exception) {
            // The key was never registered: its device key would be an orphan.
            if (deviceKey != null) attestService.deleteDeviceKey(keyId)
            throw e
        }
        tokenStore.writeAttestKeyId(keyId)
        SalesLog.info(SalesLog.Category.HTTP, "device attest key registered" + if (deviceKey != null) " (with a device key)" else "")
        return keyId
    }

    /**
     * What an asserted call proves itself with when it cannot ride the
     * device's trust: a fresh [Assertion], or — when Play could not issue a
     * token, or the server could not verify the registration (`503
     * integrity_unavailable`), and the server speaks the protocol —
     * [Unavailable]: the call becomes a claim and the server decides
     * (`central_sales_rest/utils/integrityTrust.js`). Its outage policy weighs
     * Google's retryable codes; any other code it refuses, and since 1.8.1 it
     * still hears it, so it can log why a device cannot attest.
     */
    private sealed class Proof {
        class Assertion(val headers: Map<String, String>) : Proof()
        class Unavailable(val code: Int, val cause: SalesError) : Proof()
    }

    private suspend fun integrityProof(bodyData: ByteArray): Proof = try {
        Proof.Assertion(attestHeaders(ensureAttestedKeyId(), bodyData))
    } catch (e: SalesError) {
        reportUnusableIntegrity(e)
        val code = unavailableCode(e)
        // Only to a server that advertised the protocol in the challenge this
        // attempt just fetched: an older one would refuse the claim anyway.
        if (code == null || serverIntegrityTrust == null) throw e
        Proof.Unavailable(code, e)
    }

    /**
     * The code an `unavailable:<code>` claim carries for [e], or null when
     * Play never ran: the IntegrityErrorCode Play reported (0 for a request
     * it never answered), or 0 when the server could not ask Google about the
     * registration. Only Google's retryable codes ([RETRYABLE_INTEGRITY_CODES])
     * are an outage; the server refuses the others (no Play Store, outdated
     * Play services, the API not enabled…) and the call surfaces the device's
     * own error, as before 1.8.1. A failed verdict or a server that cannot be
     * reached carries no code and surfaces as it is.
     */
    private fun unavailableCode(e: SalesError): Int? = when {
        e is SalesError.Network && e.integrityErrorCode != null -> e.integrityErrorCode
        e is SalesError.Http && e.status == 503 && e.errorCode == "integrity_unavailable" -> 0
        else -> null
    }

    private val reportedIntegrityCodes = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    /**
     * A Play Integrity error that no retry fixes: say it loudly, once per code
     * per process — a misconfigured app (the API not enabled, a bad project
     * number) must not look like a flaky network. The call itself fails with
     * the error, `integrityErrorCode` set.
     */
    private fun reportUnusableIntegrity(e: SalesError) {
        val code = (e as? SalesError.Network)?.integrityErrorCode ?: return
        if (code in RETRYABLE_INTEGRITY_CODES || !reportedIntegrityCodes.add(code)) return
        SalesLog.error(
            SalesLog.Category.SDK,
            "Play Integrity cannot attest on this device or app: ${PlayIntegrityAttestService.codeName(code)} ($code). " +
                "Not an outage, not retried as one — fix the device (update the Play Store / Play services) or the app's " +
                "Play Console setup (Play Integrity API, Cloud project). See developer.android.com/google/play/integrity/error-codes",
        )
    }

    /**
     * Assertion headers for one asserted call with [keyId]. clientDataHash =
     * SHA256(challengeBytes ‖ SHA256(exact body bytes)) — must match the
     * server's recipe bit-for-bit. Since 1.6.1 a key with a device key signs
     * its token calls too — `x-attest-assertion: <token>.<signature>` — so a
     * token minted on another device cannot pass as this one (the server
     * checks the signature before it spends a decode).
     */
    private suspend fun attestHeaders(keyId: String, bodyData: ByteArray): Map<String, String> {
        if (!attestService.isSupported) throw SalesError.AttestUnsupported()
        val challenge = fetchAttestChallenge()
        val challengeData = Base64Url.decode(challenge)
            ?: throw SalesError.InvalidState("server challenge was not base64url")
        val clientDataHash = sha256(challengeData + sha256(bodyData))

        var activeKeyId = keyId
        var signature: ByteArray?
        var assertion: ByteArray
        try {
            // The signature first: it is local and cheap, and a device key that
            // turns out to be gone then costs no token.
            signature = tokenSignature(activeKeyId, clientDataHash)
            assertion = attestService.generateAssertion(activeKeyId, clientDataHash)
        } catch (e: AttestKeyInvalidatedException) {
            // The stored key (or its device key) can no longer sign: the
            // platform lost it. Discard it, attest a fresh key, and sign once
            // more. The challenge above is not consumed until the asserted
            // request reaches the server, so it stays valid here.
            //
            // Nothing else gets here (1.4.2, the Swift SDK's 130fbfa): any
            // other failure — for Play Integrity an offline device, a quota, a
            // busy Google, an outdated Play Store, a busy Keystore — surfaces
            // with the key kept. A new key costs a fresh attestation, leaves an
            // orphaned device record on the server, and the user's token is
            // bound to the old key (403 token_key_mismatch → a re-mint), so
            // replacing it on a transient error only multiplied the failures.
            // The server says when it does not know a key (401
            // unknown_attest_key, below).
            SalesLog.warn(SalesLog.Category.SDK, "stored attest key can no longer sign (${e.message}) — registering a new key")
            discardAttestKey(activeKeyId)
            activeKeyId = ensureAttestedKeyId()
            signature = tokenSignature(activeKeyId, clientDataHash)
            assertion = attestService.generateAssertion(activeKeyId, clientDataHash)
        }
        return mapOf(
            "x-attest-key-id" to activeKeyId,
            "x-attest-challenge" to challenge,
            "x-attest-assertion" to Base64Url.encodeStandard(assertion) + (signature?.let { "." + Base64Url.encodeStandard(it) } ?: ""),
        )
    }

    /**
     * The device-key signature a token call of [keyId] carries (1.6.1), or
     * null: no device key (a key from SDK ≤1.5, or one the Keystore lost — the
     * server then names the key unknown and a new one is registered), or a
     * server that does not speak the protocol (it would read the assertion as
     * one base64 token). Throws [AttestKeyInvalidatedException] for a device
     * key gone for good; a Keystore that cannot read or sign right now fails
     * the call with the key kept.
     */
    private suspend fun tokenSignature(keyId: String, clientDataHash: ByteArray): ByteArray? {
        if (serverIntegrityTrust == null || !attestService.supportsDeviceKey) return null
        return when (val state = deviceKeyState(keyId)) {
            is DeviceKeyState.Missing -> null
            is DeviceKeyState.Unreadable -> throw unreadableDeviceKey(keyId, state.cause)
            is DeviceKeyState.Present -> signWithDeviceKey(keyId, clientDataHash)
        }
    }

    /**
     * The device key's signature; only a key gone for good — or one that has
     * kept failing long enough to count as lost (1.6.2) — is
     * [AttestKeyInvalidatedException].
     */
    private suspend fun signWithDeviceKey(keyId: String, data: ByteArray): ByteArray = try {
        attestService.signWithDeviceKey(keyId, data).also { clearDeviceKeyFailures() }
    } catch (e: AttestKeyInvalidatedException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw unreadableDeviceKey(keyId, e)
    }

    /**
     * Headers of a call signed by [keyId]'s device key — `<signal>:<signature>`
     * over clientDataHash for a fresh challenge (no Google call) — or null when
     * the device key is gone (the stored key is then dropped, its device key
     * deleted, and the next proof registers a new one).
     */
    private suspend fun signedHeaders(keyId: String, bodyData: ByteArray, signal: String): Map<String, String>? {
        val challenge = fetchAttestChallenge()
        val challengeData = Base64Url.decode(challenge)
            ?: throw SalesError.InvalidState("server challenge was not base64url")
        val signature = try {
            signWithDeviceKey(keyId, sha256(challengeData + sha256(bodyData)))
        } catch (e: AttestKeyInvalidatedException) {
            SalesLog.warn(SalesLog.Category.SDK, "device key can no longer sign (${e.message}) — registering a new key")
            discardAttestKey(keyId)
            return null
        }
        return mapOf(
            "x-attest-key-id" to keyId,
            "x-attest-challenge" to challenge,
            "x-attest-assertion" to "$signal:${Base64Url.encodeStandard(signature)}",
        )
    }

    /**
     * The stored key, when it has a device key to sign with. A Keystore that
     * cannot tell right now fails the call — unless the key has kept failing
     * long enough to count as lost (1.6.2): it is then dropped, and the call
     * goes on without one.
     */
    private suspend fun signingKeyId(): String? {
        val keyId = tokenStore.readAttestKeyId() ?: return null
        return when (val state = deviceKeyState(keyId)) {
            is DeviceKeyState.Present -> keyId
            is DeviceKeyState.Missing -> null
            is DeviceKeyState.Unreadable -> when (val e = unreadableDeviceKey(keyId, state.cause)) {
                is AttestKeyInvalidatedException -> {
                    discardAttestKey(keyId)
                    null
                }
                else -> throw e
            }
        }
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    /** One asserted request at a time, from signing until the server answers (see [request]). */
    private val assertionTurn = Mutex()

    /**
     * One asserted call (1.6.0).
     *
     * Trust first: when the server advertised that it trusts a verified
     * device, this call carries a user session, and the stored key has a
     * device key, the call goes out signed by it (`trust:<signature>`) — no
     * Play Integrity token. Only `401 attestation_required` (trust missing or
     * stale) costs a token, and the call is retried once with it.
     *
     * When Play cannot issue that token, the call goes out as an
     * `unavailable:<code>` claim — signed when there is a device key — and the
     * server decides: its outage policy for Google's retryable reasons, a
     * refusal for any other (sent since 1.8.1, so the server can log it). A
     * claim it refuses surfaces the device's own error, as 1.4.3 did. A token the
     * server could not verify (`503 integrity_unavailable`) is the answer: the
     * token call carries the device key's signature (1.6.1), so the server has
     * already weighed the outage grace on it (1.6.0 sent a second, claim call).
     */
    private suspend fun sendAsserted(
        url: String,
        method: String,
        endpoint: SalesConfig.Endpoint,
        headers: Map<String, String>,
        bodyData: ByteArray?,
    ): HttpTransport.Response {
        val body = bodyData ?: ByteArray(0)
        val trustSeconds = serverIntegrityTrust ?: 0
        val storedKey = tokenStore.readAttestKeyId()
        // What the Keystore says about the stored key's device key — only for
        // a server that speaks the protocol.
        val keyState = if (storedKey != null && serverIntegrityTrust != null && attestService.supportsDeviceKey) {
            deviceKeyState(storedKey)
        } else {
            null
        }
        // A Keystore that cannot tell right now: fail the call and keep the key
        // (1.6.1). Replacing it would cost a registration and orphan the key;
        // going on without its signature, the server would refuse the token.
        // A key that has kept failing long enough counts as lost (1.6.2): it is
        // dropped here, and this call registers a new one.
        if (keyState is DeviceKeyState.Unreadable && storedKey != null) {
            when (val e = unreadableDeviceKey(storedKey, keyState.cause)) {
                is AttestKeyInvalidatedException -> discardAttestKey(storedKey)
                else -> throw e
            }
        }
        if (storedKey != null && keyState === DeviceKeyState.Missing && trustSeconds > 0 && deviceKeysAllowed()) {
            // A key registered before 1.6.0, or whose device key is gone:
            // register one with a device key — one token, once — so the calls
            // after it can ride the trust.
            SalesLog.info(SalesLog.Category.SDK, "registering an attest key with a device key (Play Integrity trust)")
            discardAttestKey(storedKey)
        }
        // Trust serves a session: a tokenless bootstrap and a restore resolve
        // an identity and always need a fresh verdict on the server.
        val signer = storedKey?.takeIf { keyState === DeviceKeyState.Present }
        if (signer != null && trustSeconds > 0 && headers.containsKey("x-user-token")) {
            val signed = signedHeaders(signer, body, "trust")
            if (signed != null) {
                val trusted = send(url, method, endpoint, headers + signed, bodyData)
                if (!hasError(trusted, 401, "attestation_required")) return trusted
                SalesLog.debug(SalesLog.Category.SDK, "device trust missing or stale for $endpoint — one Play Integrity token")
            }
        }
        return when (val proof = integrityProof(body)) {
            is Proof.Assertion -> send(url, method, endpoint, headers + proof.headers, bodyData)
            is Proof.Unavailable -> {
                val claimKey = signingKeyId()
                val claim = claimKey?.let { signedHeaders(it, body, "unavailable:${proof.code}") }
                    // No device key: nothing proves which device this is, so
                    // the claim names no key (only the server's own view of an
                    // outage can admit it).
                    ?: mapOf("x-attest-assertion" to "unavailable:${proof.code}")
                val resp = send(url, method, endpoint, headers + claim, bodyData)
                if (isIntegrityRefusal(resp)) {
                    val err = parseApiError(resp.body, resp.status)
                    SalesLog.warn(SalesLog.Category.HTTP, "← ${resp.status} $endpoint error=${err.error} (outage claim refused)")
                    throw proof.cause
                }
                resp
            }
        }
    }

    private fun hasError(resp: HttpTransport.Response, status: Int, code: String): Boolean =
        resp.status == status && parseApiError(resp.body, resp.status).error == code

    /** The server's gate said no to an outage claim (anything else is the endpoint's own answer). */
    private fun isIntegrityRefusal(resp: HttpTransport.Response): Boolean {
        val code = if (resp.status == 401 || resp.status == 503) parseApiError(resp.body, resp.status).error else return false
        return (resp.status == 503 && code == "integrity_unavailable") || (resp.status == 401 && code in attestErrorCodes)
    }

    private companion object {
        /** The Play Integrity protocol this SDK speaks: signed trust and claims (1.6.0), signed tokens (1.6.1). */
        const val INTEGRITY_PROTOCOL = 2

        /** After the Keystore failed to make a device key, try again after this long (1.6.1): weekly, not every launch. */
        const val DEVICE_KEY_RETRY_MS: Long = 7L * 24 * 3600 * 1000

        /** The no-backup file holding [deviceLocal] (1.6.2). */
        const val DEVICE_LOCAL_FILE = "salescentral-device.properties"

        /**
         * A device key that fails to read or sign this many times in a row,
         * over at least [DEVICE_KEY_LOST_AFTER_MS], counts as lost (1.6.2): a
         * transient Keystore problem is gone well within an hour.
         */
        const val DEVICE_KEY_LOST_AFTER_FAILURES = 3L
        const val DEVICE_KEY_LOST_AFTER_MS: Long = 3600L * 1000

        // [deviceLocal] keys.
        const val DL_RETRY_AT = "device_key_retry_at_ms"
        const val DL_FAILING_KEY = "device_key_failing_key"
        const val DL_FAILURES = "device_key_failures"
        const val DL_FAILING_SINCE = "device_key_failing_since_ms"

        /**
         * Google's "retry with exponential backoff" codes
         * (developer.android.com/google/play/integrity/error-codes) — NETWORK_ERROR,
         * TOO_MANY_REQUESTS, GOOGLE_SERVER_UNAVAILABLE, CLIENT_TRANSIENT_ERROR,
         * INTERNAL_ERROR — and 0, a request Play never answered: the only ones
         * claimed as an outage. The server keeps the same list.
         */
        val RETRYABLE_INTEGRITY_CODES: Set<Int> = setOf(
            com.google.android.play.core.integrity.model.IntegrityErrorCode.NETWORK_ERROR,
            com.google.android.play.core.integrity.model.IntegrityErrorCode.TOO_MANY_REQUESTS,
            com.google.android.play.core.integrity.model.IntegrityErrorCode.GOOGLE_SERVER_UNAVAILABLE,
            com.google.android.play.core.integrity.model.IntegrityErrorCode.CLIENT_TRANSIENT_ERROR,
            com.google.android.play.core.integrity.model.IntegrityErrorCode.INTERNAL_ERROR,
            0,
        )
    }

    private suspend fun send(
        url: String,
        method: String,
        endpoint: SalesConfig.Endpoint,
        headers: Map<String, String>,
        bodyData: ByteArray?,
    ): HttpTransport.Response {
        SalesLog.debug(SalesLog.Category.HTTP, "→ $method $endpoint")
        return try {
            transport.execute(url, method, headers, bodyData)
        } catch (e: IOException) {
            SalesLog.error(SalesLog.Category.HTTP, "✗ $method $endpoint network: ${e.message}")
            throw SalesError.Network(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun request(
        endpoint: SalesConfig.Endpoint,
        method: String,
        body: JSONObject?,
        attachUserToken: Boolean,
        isAttestRetry: Boolean = false,
        /**
         * The session this request belongs to. A caller that writes the answer takes it before the
         * call and checks its epoch on the way back, so the token sent and the epoch checked match.
         */
        session: SessionSnapshot = sessionSnapshot(),
    ): JSONObject {
        val url = config.urlFor(endpoint)
        val epoch = session.epoch
        val headers = mutableMapOf<String, String>()
        headers["x-app-key"] = config.apiKey
        // The user token as of the call, read BEFORE waiting for a turn below
        // (the Swift SDK's 130fbfa): a call queued behind a 403
        // token_key_mismatch must not read the store while that call re-mints
        // (it is empty then) — the server answers a tokenless spend 401 and
        // makes a NEW user for a tokenless properties update.
        if (attachUserToken) {
            session.userToken?.let { headers["x-user-token"] = it }
        }
        val bodyData: ByteArray? = body?.toString()?.toByteArray(Charsets.UTF_8)
        if (bodyData != null) headers["Content-Type"] = "application/json"
        val start = System.currentTimeMillis()
        val resp = if (endpoint in assertedEndpoints && attestService.isSupported) {
            // Asserted calls take turns (1.4.2, the Swift SDK's 130fbfa): one
            // at a time, from signing until the server answers. Parallel
            // integrity requests at app start each cost a token and, failing
            // together, each used to replace the key (see attestHeaders). FIFO
            // (kotlinx Mutex is fair). Released before the retry paths below
            // re-enter request(). Since 1.5.0 the turn also covers the
            // trust-first attempt, so calls queued behind a stale trust wait
            // for the one token it costs and then ride the renewed trust.
            assertionTurn.withLock { sendAsserted(url, method, endpoint, headers, bodyData) }
        } else {
            if (endpoint in assertedEndpoints) {
                // This platform cannot produce an attestation the server can
                // verify ("playIntegrity" is off in SalesCentral.json). Signal
                // it explicitly — the server quarantines the session as a
                // SANDBOX identity: play-money credits, Sandbox-only receipts,
                // excluded from production analytics.
                headers["x-attest-unsupported"] = "1"
                if (!warnedUnattested) {
                    warnedUnattested = true
                    SalesLog.warn(
                        SalesLog.Category.SDK,
                        "Device attestation unavailable — running UNATTESTED. This identity is SANDBOX " +
                            "(excluded from production data). Set \"playIntegrity\": true in SalesCentral.json " +
                            "(regenerate it from the admin) for production identities.",
                    )
                }
            }
            send(url, method, endpoint, headers, bodyData)
        }
        val ms = System.currentTimeMillis() - start
        if (resp.status !in 200..299) {
            val err = parseApiError(resp.body, resp.status)
            SalesLog.warn(
                SalesLog.Category.HTTP,
                "← ${resp.status} $endpoint (${ms}ms) error=${err.error}" +
                    (err.message?.let { " message=$it" } ?: ""),
            )
            // Ingest state the server attached to the error body before
            // throwing — the response is authoritative even on a 4xx, for the
            // session it was sent in.
            err.retention?.let { r -> writeIfCurrent(epoch, "an error body's retention") { _retentionStatus = r } }
            // Attest rejections are about the DEVICE key, not the user
            // session — recover the key, don't wipe the user.
            if (resp.status == 401 && err.error == "unknown_attest_key" &&
                endpoint in assertedEndpoints && !isAttestRetry
            ) {
                // The server does not know the key — or, since 1.6.1, knows it
                // with a device key this install no longer holds. Drop it and its
                // device key, register a new one, retry once — in the same session:
                // the original user token and epoch, never a token adopted meanwhile.
                tokenStore.readAttestKeyId()?.let { discardAttestKey(it) } ?: tokenStore.clearAttestKeyId()
                return request(endpoint, method, body, attachUserToken, isAttestRetry = true, session = session)
            }
            // 403 token_key_mismatch: the user JWT is bound to a previous
            // device key (e.g. after re-attestation) — the session is stale,
            // not the key. Re-mint the JWT against the current key, retry once.
            // A request sent before an account switch is stale: no re-mint and no retry (the retry
            // would carry the holder's token and run this call against the holder's account) — the
            // 403 is thrown below.
            if (resp.status == 403 && err.error == "token_key_mismatch" &&
                endpoint in assertedEndpoints && attachUserToken && !isAttestRetry
            ) {
                var wasLinked = false
                val current = synchronized(lock) {
                    (epoch == sessionEpoch).also {
                        if (it) {
                            wasLinked = linkedSession
                            tokenStore.clear()
                            setLinkedSession(false)
                        }
                    }
                }
                if (current) {
                    // A tokenless re-mint resolves the install's clientId to its OWN user, never to
                    // an account holder it had switched to: announce that, once the re-mint landed
                    // (or failed), so the app's re-link finds a session to send.
                    try {
                        ensureUser()
                    } finally {
                        if (wasLinked) announceSessionReplaced("403 token_key_mismatch re-mint")
                    }
                    return request(endpoint, method, body, attachUserToken, isAttestRetry = true)
                }
            }
            // 401 → user token is invalid. Wipe it so the next call starts
            // fresh via /users instead of looping on bad credentials. Also drop
            // the cached user + derived caches: otherwise the app keeps showing
            // the last-known (possibly premium) state the server just
            // invalidated. We keep the clientId so the next ensureUser()
            // de-dupes back to the SAME guest rather than minting a new one —
            // a 401 is an expired session, not an identity reset.
            if (resp.status == 401 && err.error !in attestErrorCodes && err.error !in sessionKeepingErrorCodes) {
                // Only the session this request was sent in: a 401 for a pre-switch token that lands
                // after linkAccount switched must not wipe the new session.
                var wasLinked = false
                val wiped = synchronized(lock) {
                    if (epoch != sessionEpoch) false else {
                        wasLinked = linkedSession
                        tokenStore.clear()
                        setLinkedSession(false)
                        _currentUser = null
                        _paywallsByKey = emptyMap()
                        _remoteConfigCache = emptyMap()
                        _experimentAssignments = emptyMap()
                        true
                    }
                }
                if (wiped) {
                    _webCheckout.value = null
                    if (wasLinked) announceSessionReplaced("401 ${err.error}")
                } else {
                    SalesLog.info(SalesLog.Category.SDK, "ignored a 401 for a request sent before an account switch")
                }
            }
            throw SalesError.Http(status = resp.status, errorCode = err.error, serverMessage = err.message)
        }
        SalesLog.debug(SalesLog.Category.HTTP, "← ${resp.status} $endpoint (${ms}ms, ${resp.body.size} bytes)")
        return try {
            if (resp.body.isEmpty()) JSONObject() else JSONObject(resp.body.decodeToString())
        } catch (e: Exception) {
            SalesLog.error(SalesLog.Category.HTTP, "✗ $method $endpoint decode: ${e.message}")
            throw SalesError.Decoding(e.message ?: "invalid JSON")
        }
    }
}

/**
 * 1.7.0: a promo code as the server stores it — NFKC, upper-case, ASCII A-Z0-9 only (the server's
 * utils/promoCodes.normaliseCode; the server's answer stays authoritative). The raw input is cut to
 * 128 UTF-16 units first, like the server's `slice(0, 128)`.
 */
internal fun normalisePromoCode(input: String): String =
    java.text.Normalizer.normalize(input.take(128), java.text.Normalizer.Form.NFKC)
        .uppercase(java.util.Locale.ROOT)
        .filter { it in 'A'..'Z' || it in '0'..'9' }
        .take(128)
