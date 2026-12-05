package com.salescentral.sdk

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import com.android.billingclient.api.ProductDetails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Top-level entry point. The SDK reads its configuration from a
 * `SalesCentral.json` file in your app's assets folder. Generate the file
 * from the admin's "SDK config" card. You then make exactly **one** call
 * from your app launch path:
 *
 * ```kotlin
 * class MyApp : Application() {
 *     override fun onCreate() {
 *         super.onCreate()
 *         MainScope().launch { SalesCentral.start(this@MyApp) }
 *     }
 * }
 * ```
 *
 * That's it — no separate config call to wire up.
 *
 * Everywhere else in your app:
 *
 * ```kotlin
 * SalesCentral.purchase(activity, product)
 * SalesCentral.shared.spendCredits(50, reason = "image_gen")
 * ```
 *
 * ## Configuration order
 * Unlike iOS (where the bundle is globally readable), Android needs a
 * [Context] to read assets — so reference [shared] / [store] only after
 * [start] or [configure] has run once. Both are idempotent.
 *
 * ## Custom config (tests, dynamic setups)
 * Call `SalesCentral.configure(context, myConfig)` before [start] to inject
 * an explicit [SalesConfig] instead of reading the assets file.
 */
object SalesCentral {

    // ------------------------------------------------------------------
    // Storage
    // ------------------------------------------------------------------

    private var _client: SalesClient? = null
    private var _store: SalesStore? = null
    private var _billing: PlayBillingConnector? = null
    private var _bootstrapped = false

    /**
     * Watches for network reconnection to retry a bootstrap that failed
     * offline. Created lazily on failure, stopped once bootstrap succeeds.
     */
    private var _reconnectMonitor: NetworkMonitor? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _sessionReplaced = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * 1.9.0: emits when the session the phone adopted from [SalesClient.linkAccount] (the account
     * holder's, after `switched: true`) is replaced by this install's own: a `403
     * token_key_mismatch` re-mint, or a 401 that wiped the session. The phone then sees its
     * original user, not the holder's purchases, until it links again — so link again on it
     * (`ensureUser()` first: after a 401 wipe there is no session until one is made). Never emits
     * for a session this install minted itself. No replay: collect it from start-up. Safe to
     * collect before [start].
     */
    val sessionReplaced: SharedFlow<Unit> = _sessionReplaced.asSharedFlow()

    /** Emit on [sessionReplaced]; never suspends, never blocks (the client calls it from its request path). */
    internal fun announceSessionReplaced() {
        _sessionReplaced.tryEmit(Unit)
    }

    /** The Play country the bootstrap's user context carried (null = none). */
    @Volatile
    private var bootstrapPlayCountry: String? = null

    /** How long start() waits for Play to name the account's country. */
    private const val PLAY_COUNTRY_WAIT_MS = 3_000L
    private val configLock = Any()

    /**
     * The single-flight job for the app's configured Play products, shared by
     * [start]'s prefetch, [loadProducts] and [reloadProducts]. Retains only a
     * fetch that succeeded with products and never starts one before the
     * SKU list is known — see [ProductsLoader] for the rule and why (1.4.1:
     * a pre-bootstrap `loadProducts()` used to pin an empty list for the
     * whole process).
     */
    private val products = ProductsLoader<ProductDetails>(
        scope,
        configuredIds = { shared.configuredProductIds },
        fetch = { forceRefreshIds -> fetchProductsFromPlay(forceRefreshIds) },
    )

    // Serializes start() — the Kotlin analog of the Swift facade's
    // @MainActor isolation. Guards _bootstrapped and the observer /
    // prefetch kick-off against concurrent start() calls (e.g. one from
    // Application.onCreate and a defensive one from a splash screen).
    private val startMutex = Mutex()

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    /**
     * Configure + bootstrap the SDK in one shot. Reads
     * `assets/SalesCentral.json` if no explicit [configure] was called,
     * then ensures a user, fetches their current subscription, starts the
     * Play purchase observer, and starts the session tracker.
     *
     * Safe to call multiple times — the bootstrap half is gated by an
     * internal flag and subsequent calls are no-ops.
     */
    suspend fun start(context: Context) {
        ensureConfigured(context)
        startMutex.withLock {
            if (_bootstrapped) {
                SalesLog.debug(SalesLog.Category.SDK, "start() called again — bootstrap already complete, no-op")
                return
            }
            SalesLog.info(SalesLog.Category.SDK, "start() — bootstrapping…")
            val store = _store!!
            // Tell the server where this user pays from (Play account country,
            // the last one remembered when Play is slow or cannot say).
            if (!shared.analyticsOnly) {
                val playCountry = _billing?.playCountry(PLAY_COUNTRY_WAIT_MS)
                _client?.playCountry = playCountry
                bootstrapPlayCountry = playCountry
            }
            // Single-flight: concurrent start()/loadProducts triggers share ONE
            // attempt (no duplicate user creation), and a failed attempt leaves
            // the store un-bootstrapped so we can retry.
            store.ensureBootstrapped()
            if (!store.didBootstrap) {
                // No user established (e.g. offline first launch). Do NOT mark
                // _bootstrapped — leave it retryable — and watch for reconnect so
                // we recover automatically once the network returns.
                SalesLog.warn(SalesLog.Category.SDK, bootstrapFailureMessage(store.lastBootstrapError))
                startReconnectMonitor(context.applicationContext)
                return
            }
            _bootstrapped = true
            _reconnectMonitor?.stop()
            _reconnectMonitor = null
            if (shared.analyticsOnly) {
                SalesLog.info(SalesLog.Category.SDK, "start() — bootstrap complete (analyticsOnly from server: skipping Play observer + product prefetch)")
                return
            }
            SalesLog.info(SalesLog.Category.SDK, "start() — bootstrap complete; starting observer + product prefetch")
            // Watch for out-of-band purchases (renewals, pending purchases
            // resolving, unacknowledged purchases from a previous run).
            _billing?.startObserving()
            // Right after bootstrap, the SalesClient knows which Play SKUs the
            // admin has registered for this app (returned from createOrFetchUser).
            // Kick off the Play lookup in the background — loadProducts() awaits
            // the same job. Don't await it here so first paint isn't blocked.
            // Anything a pre-bootstrap / offline attempt left behind is gone
            // by now (ProductsLoader keeps only in-flight or non-empty jobs),
            // so this never inherits an empty or failed result.
            products.prefetch()
        }
    }

    /**
     * [start]'s log line for a failed bootstrap (1.4.2, the Swift SDK's
     * 130fbfa). Only a transport error means the device is probably offline;
     * a server rejection or a Play Integrity failure on an online device says
     * what it actually was — it used to say "likely offline" for everything.
     */
    internal fun bootstrapFailureMessage(error: Throwable?): String {
        val retry = "Watching for reconnect to retry."
        return when {
            error == null -> "start() — bootstrap failed (no user). $retry"
            error is SalesError.Network && error.integrityErrorCode != null ->
                "start() — bootstrap failed: Play Integrity could not sign the request " +
                    "(error ${error.integrityErrorCode}): ${error.message}. $retry"
            error is SalesError.Network -> "start() — bootstrap failed: ${error.message}; likely offline. $retry"
            error is SalesError.Http ->
                "start() — bootstrap failed: server answered HTTP ${error.status} ${error.errorCode}. $retry"
            else -> "start() — bootstrap failed: $error. $retry"
        }
    }

    /**
     * Watch for network reconnection and retry [start] once we're online,
     * so a first launch with no internet recovers without the user
     * relaunching the app. Idempotent; stopped once bootstrap completes.
     */
    private fun startReconnectMonitor(appContext: Context) {
        if (_reconnectMonitor != null) return
        val m = NetworkMonitor(appContext)
        m.onReconnect = { scope.launch { start(appContext) } }
        _reconnectMonitor = m
        m.start()
    }

    /**
     * Inject an explicit [SalesConfig] instead of reading the assets file.
     * Useful in tests and apps that resolve config from a remote service.
     *
     * First call wins; later calls are ignored. Use [reset] first to
     * re-configure mid-process.
     */
    fun configure(context: Context, config: SalesConfig) {
        synchronized(configLock) {
            if (_client != null) {
                SalesLog.debug(SalesLog.Category.SDK, "configure() ignored — already configured")
                return
            }
            val appContext = context.applicationContext
            // Default logging on for debuggable builds (the analog of the
            // Swift SDK's DEBUG default).
            if ((appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                SalesLog.isEnabled = true
            }
            val resolved = if (config.tokenStore == null) {
                config.withTokenStore(SharedPrefsTokenStore(appContext))
            } else {
                config
            }
            val attest: DeviceAttestService = if (resolved.playIntegrity) {
                PlayIntegrityAttestService(appContext)
            } else {
                UnsupportedAttestService()
            }
            val client = SalesClient(resolved, attestService = attest, androidContext = appContext)
            val billing = PlayBillingConnector(appContext, client)
            client.receiptsProvider = { billing.queryCurrentReceipts() }
            val store = SalesStore(client)
            billing.onObservedPurchaseApplied = { store.refreshSubscription() }
            client.onSessionReplaced = { announceSessionReplaced() }
            // Play answered after start() stopped waiting: send the context again, once.
            billing.onPlayCountry = { country ->
                if (country != bootstrapPlayCountry) {
                    bootstrapPlayCountry = country
                    scope.launch { store.refreshConfig() }
                }
            }
            // Every return to the foreground re-sweeps Play's purchases: ones
            // that completed while the app was away, and retries that are due.
            store.foregroundHook = { billing.onForeground() }
            // Any successful bootstrap starts the observer and its retries —
            // the app's own store.bootstrap() refreshes too, not only start()'s.
            store.onBootstrapped = { billing.startObserving() }
            _client = client
            _billing = billing
            _store = store
            SalesLog.info(SalesLog.Category.SDK, "configured for baseURL=${resolved.baseUrl}")
        }
    }

    /**
     * Drop the configured client (test hook). After [reset], the next
     * [start] / [configure] re-reads configuration.
     */
    fun reset() {
        synchronized(configLock) {
            SalesLog.debug(SalesLog.Category.SDK, "reset() — clearing configuration")
            products.reset()
            _reconnectMonitor?.stop()
            _reconnectMonitor = null
            _client?.shutdownOutbox()
            // Stop its sweeps, retry timer and network watch, and release its
            // Play connection: a later configure() builds a new connector.
            _billing?.shutdown()
            _client = null
            _store = null
            _billing = null
            _bootstrapped = false
        }
    }

    // ------------------------------------------------------------------
    // Shared instances
    // ------------------------------------------------------------------

    /**
     * The shared [SalesClient]. Available after the first [configure] /
     * [start] call — reference it from anywhere for direct API calls.
     */
    val shared: SalesClient
        get() = _client ?: throw IllegalStateException(
            "SalesCentral is not configured — call SalesCentral.start(context) " +
                "(or configure(context, config)) from your Application.onCreate first.",
        )

    /**
     * The shared [SalesStore]. Collect its [SalesStore.user] /
     * [SalesStore.subscription] flows to drive UI re-renders when user /
     * subscription state changes.
     */
    val store: SalesStore
        get() = _store ?: throw IllegalStateException(
            "SalesCentral is not configured — call SalesCentral.start(context) " +
                "(or configure(context, config)) from your Application.onCreate first.",
        )

    /** Has the SDK been configured (via [start] or [configure])? */
    val isConfigured: Boolean get() = _client != null

    /** Throw when a transaction API is invoked on the facade while the server reports analyticsOnly. */
    private fun guardTransactionsAllowed(operation: String) {
        if (shared.analyticsOnly) {
            SalesLog.warn(SalesLog.Category.SDK, "$operation blocked — server reports analyticsOnly for this platform")
            throw SalesError.InvalidState("analytics_only")
        }
    }

    // ------------------------------------------------------------------
    // Logging
    // ------------------------------------------------------------------

    /**
     * Toggle SDK logging. Verbose by default in debuggable builds; silent
     * in release. Lines route through logcat under the tag `SalesCentral`.
     */
    var loggingEnabled: Boolean
        get() = SalesLog.isEnabled
        set(value) {
            SalesLog.isEnabled = value
        }

    // ------------------------------------------------------------------
    // Products
    // ------------------------------------------------------------------

    /**
     * Fetch the Play products the admin registered for this app.
     *
     * **You don't pass identifiers.** The SDK already knows them — the
     * configured SKUs come down with [start]'s `ensureUser` round-trip,
     * so the app can stay product-list-agnostic. Add / remove products
     * from the admin panel and they appear / disappear here on the next
     * launch, without an app update.
     *
     * Behavior:
     *   - If [start] already kicked off the load and it finished with
     *     products: returns the cached list immediately.
     *   - If a load is in flight ([start]'s prefetch or another caller's):
     *     awaits it.
     *   - If [start] hasn't completed bootstrap yet — the SDK does not know
     *     the SKU list — returns an empty list WITHOUT caching it; the next
     *     call (or [start]'s prefetch once bootstrap lands) fetches for real.
     *     Gate your paywall on bootstrap (`store.user` non-null) if an empty
     *     answer here is not acceptable. Same empty, uncached answer when
     *     the admin registered no products.
     *   - A load that failed (Play unreachable) or came back empty is not
     *     retained either: the next call retries instead of replaying it.
     *
     * Concurrent callers all share the same in-flight job. Use
     * [reloadProducts] to force a fresh fetch (e.g. after the operator
     * just added a new product).
     */
    suspend fun loadProducts(): List<ProductDetails> {
        guardTransactionsAllowed("loadProducts") // also throws a descriptive error when unconfigured (via shared)
        return try {
            products.load().also {
                SalesLog.info(SalesLog.Category.STORE, "loadProducts() returned ${it.size} product(s)")
            }
        } catch (e: Exception) {
            SalesLog.error(SalesLog.Category.STORE, "loadProducts() failed: ${e.message}")
            throw e
        }
    }

    /**
     * The web (FreeKassa) products this user is offered, from the bootstrap.
     * Bootstraps first when nothing is bootstrapped yet (offline leaves it
     * empty). Empty when the server offers no web checkout. Only reads the
     * bundle, so it works in analytics-only mode too.
     */
    suspend fun loadWebProducts(): List<WebProduct> {
        if (!store.didBootstrap) store.ensureBootstrapped()
        return shared.webCheckout.value?.products.orEmpty()
    }

    /**
     * Force a refetch of the registered SKUs + Play lookup. Use after an
     * admin-panel change you want to pick up without restarting the app.
     * Otherwise [start] does this once per launch. Replaces the retained
     * list; a failed or empty refetch is not retained (see [loadProducts]).
     */
    suspend fun reloadProducts(): List<ProductDetails> {
        guardTransactionsAllowed("reloadProducts")
        SalesLog.info(SalesLog.Category.STORE, "reloadProducts() — refetching SKUs + Play lookup")
        return try {
            products.reload().also {
                SalesLog.info(SalesLog.Category.STORE, "reloadProducts() returned ${it.size} product(s)")
            }
        } catch (e: Exception) {
            SalesLog.error(SalesLog.Category.STORE, "reloadProducts() failed: ${e.message}")
            throw e
        }
    }

    /**
     * Convenience: look up a single registered product by SKU. Returns
     * null if the admin hasn't configured this id (or Google Play doesn't
     * recognize it).
     */
    suspend fun loadProduct(identifier: String): ProductDetails? =
        loadProducts().firstOrNull { it.productId == identifier }

    /**
     * Ask the client for the registered SKUs, then resolve them with Play.
     * Optionally re-runs `ensureUser` first so a freshly added product in
     * the admin shows up without a relaunch.
     */
    private suspend fun fetchProductsFromPlay(forceRefreshIds: Boolean = false): List<ProductDetails> {
        val client = shared
        val billing = _billing ?: throw SalesError.InvalidState("billing connector missing")
        if (forceRefreshIds) {
            SalesLog.debug(SalesLog.Category.STORE, "fetchProductsFromPlay — forcing ensureUser to refresh SKU list")
            client.ensureUser()
        }
        val ids = client.configuredProductIds
        SalesLog.debug(
            SalesLog.Category.STORE,
            "fetchProductsFromPlay — asking Play for ${ids.size} SKU(s): ${ids.joinToString(", ")}",
        )
        if (ids.isEmpty()) {
            SalesLog.warn(SalesLog.Category.STORE, "fetchProductsFromPlay — no SKUs registered for this app in the admin")
            return emptyList()
        }
        return billing.loadProducts(ids)
    }

    // ------------------------------------------------------------------
    // Purchase (end-to-end)
    // ------------------------------------------------------------------

    /**
     * Drive Google Play's purchase dialog, upload the receipt to your
     * SalesCentral backend, apply effects on the user, acknowledge the
     * purchase once the server applied it so Google doesn't auto-refund it,
     * and refresh the shared [SalesStore] so UI sees the new state immediately.
     *
     * UI should branch on the returned [PurchaseResult] for normal flow
     * outcomes ([PurchaseResult.NotEntitled]: rejected for good, left for
     * Google to refund; [PurchaseResult.Success.alreadyApplied]: nothing new
     * was charged — not a sale) and catch for failures — and catch
     * [SalesError.ReceiptUpload] separately: it is the one thrown failure
     * where Play has already charged the user (the upload failed, or the
     * server could not apply the receipt yet — `e.code` says why, e.g.
     * `product_not_registered`); the SDK re-uploads it on its own, see that
     * error's doc, so the copy must not read as "nothing happened".
     *
     * A [SalesError.InvalidState] `billing_error_<code>` is Play reporting a
     * failure for the sheet. Usually nothing was charged, but Play can report
     * an `ERROR` / `NETWORK_ERROR` (or an OK with no purchase) for a purchase
     * it then completes; the SDK's sweep finds such a purchase in Play's list
     * and applies it, so never promise "you were not charged" for it.
     *
     * [offerToken] selects a specific subscription offer; when null the
     * product's first offer is used.
     */
    suspend fun purchase(
        activity: Activity,
        product: ProductDetails,
        offerToken: String? = null,
    ): PurchaseResult {
        guardTransactionsAllowed("purchase")
        val billing = _billing ?: throw IllegalStateException(
            "SalesCentral is not configured — call SalesCentral.start(context) first.",
        )
        val result = billing.purchase(activity, product, offerToken)
        if (result is PurchaseResult.Success || result is PurchaseResult.NotEntitled) {
            store.syncAfterPurchase(shared.currentUser)
        }
        return result
    }

    /**
     * Convenience: look up the product by id and purchase it in one call.
     * The lookup hits the SDK's product cache (populated by [start]), so
     * it's free after first launch.
     *
     * Throws `SalesError.InvalidState("product_not_found:<id>")` when:
     *   - the admin hasn't registered this SKU, OR
     *   - Google Play doesn't recognize it (typo, missing in Play Console).
     */
    suspend fun purchase(activity: Activity, productId: String): PurchaseResult {
        val product = loadProduct(productId)
            ?: throw SalesError.InvalidState("product_not_found:$productId")
        return purchase(activity, product)
    }

    // ------------------------------------------------------------------
    // Push notifications
    // ------------------------------------------------------------------

    /**
     * Register the FCM registration token your `FirebaseMessagingService`
     * received in `onNewToken`. The SDK captures the current notification
     * permission state and ships both up to the backend via
     * `updateContext`. Re-registering the same token is cheap — the
     * backend dedupes and just bumps `lastUsedAt`.
     *
     * ```kotlin
     * override fun onNewToken(token: String) {
     *     scope.launch { runCatching { SalesCentral.registerPushToken(token) } }
     * }
     * ```
     *
     * The server sends push campaigns to the stored token through FCM.
     */
    suspend fun registerPushToken(token: String) {
        val client = shared
        val context = client.androidContext
        val push = PushContext(
            token = token,
            // FCM has no sandbox/production split like APNs.
            environment = "production",
            authStatus = context?.let { pushAuthStatusString(it) },
            appVersion = context?.let { AppContext.current(it).version },
            bundleId = context?.packageName,
        )
        SalesLog.info(
            SalesLog.Category.PUSH,
            "registerPushToken — auth=${push.authStatus ?: "nil"} token=${token.take(8)}…",
        )
        client.updateContext(UserContext(push = push))
    }

    /**
     * Tell the backend this device no longer wants to receive pushes.
     * Marks the most recent token inactive on the user record. The token
     * itself is left in the array so we can resurrect it if the user
     * opts back in.
     */
    suspend fun unregisterPushToken() {
        val client = shared
        SalesLog.info(SalesLog.Category.PUSH, "unregisterPushToken")
        val push = PushContext(
            authStatus = client.androidContext?.let { pushAuthStatusString(it) },
        )
        client.updateContext(UserContext(push = push))
    }

    /**
     * Read the current notification permission as the string the backend
     * stores. Android exposes a boolean, so this maps to
     * "authorized" / "denied".
     */
    private fun pushAuthStatusString(context: Context): String? {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return null
            if (nm.areNotificationsEnabled()) "authorized" else "denied"
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Private
    // ------------------------------------------------------------------

    /**
     * Lazily configure from `assets/SalesCentral.json` if no explicit
     * [configure] has been called yet.
     */
    private fun ensureConfigured(context: Context) {
        if (_client != null) return
        configure(context, SalesConfig.fromAssets(context))
    }
}

// ----------------------------------------------------------------------
// SalesPaywall extension
// ----------------------------------------------------------------------

/**
 * Load the Play [ProductDetails] for this paywall in one call.
 *
 * Equivalent to `SalesCentral.loadProducts().filter` + a reorder, but
 * folded into one ergonomic call. The SDK already prefetched every
 * registered product during [SalesCentral.start] (or on first
 * [SalesCentral.loadProducts] access), so this is just an in-memory filter
 * most of the time — no extra Play round-trip per paywall. Before bootstrap
 * has delivered the SKU list this resolves to an empty list that is not
 * cached (see [SalesCentral.loadProducts]) — gate the paywall on
 * `store.user` if that matters.
 *
 * The returned list preserves `paywall.productIds` order so the operator's
 * chosen display order is honoured. SKUs the admin lists that Google Play
 * doesn't recognise are silently dropped from the result; inspect
 * `paywall.productIds.size` vs `products.size` if that mismatch matters
 * to you.
 *
 * ```kotlin
 * val paywall = SalesCentral.shared.paywall(key = "main")
 * val products = paywall.loadProducts()   // List<ProductDetails>
 * ```
 */
suspend fun SalesPaywall.loadProducts(): List<ProductDetails> {
    SalesLog.debug(SalesLog.Category.PAYWALL, "paywall.loadProducts() — $key wants ${productIds.size} SKU(s)")
    val all = SalesCentral.loadProducts()
    val byId = all.associateBy { it.productId }
    val products = productIds.mapNotNull { byId[it] }
    if (products.size < productIds.size) {
        val missing = productIds.filter { it !in byId }
        SalesLog.warn(
            SalesLog.Category.PAYWALL,
            "paywall.loadProducts() — $key missing ${missing.size} SKU(s): ${missing.joinToString(", ")}",
        )
    }
    SalesLog.info(SalesLog.Category.PAYWALL, "paywall.loadProducts() — $key resolved ${products.size} product(s)")
    return products
}
