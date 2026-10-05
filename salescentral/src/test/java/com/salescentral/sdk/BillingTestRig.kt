package com.salescentral.sdk

import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

/**
 * One [PlayBillingConnector] over [FakePlayStore] (Play) and a client on
 * [FakeTransport] (the SalesCentral server), whose background work — the
 * observer path, sweeps, retry timers — runs on [test]'s scheduler: the test
 * drives it with `runCurrent()` / `advanceTimeBy()`, and the connector's
 * clock is the scheduler's virtual time.
 *
 * [ledger] and [play] can be handed over from an earlier rig to model a
 * process restart: the same device (Play's purchases) and the same app data
 * (the SDK's purchase ledger), a brand-new connector and client.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class BillingTestRig(
    private val test: TestScope,
    val ledger: PurchaseLedger = InMemoryPurchaseLedger(),
    val play: FakePlayStore = FakePlayStore(),
    /** The jitter draw; 0.5 = no jitter, so waits are exactly the schedule's. */
    random: () -> Double = { 0.5 },
) {
    val transport = FakeTransport()
    val client = TestFixtures.client(transport)
    val scope = CoroutineScope(StandardTestDispatcher(test.testScheduler) + SupervisorJob())
    val monitors = mutableListOf<FakeReconnectMonitor>()
    var observedApplied = 0

    val connector = PlayBillingConnector(
        store = play,
        client = client,
        onObservedPurchaseApplied = { observedApplied++ },
        scope = scope,
        ledger = ledger,
        nowMs = { test.testScheduler.currentTime },
        reconnectMonitorFactory = { FakeReconnectMonitor().also { monitors += it } },
        random = random,
    )

    /** Absorb the server's real catalog ([ServerFixtures.PRODUCTS_JSON]), as bootstrap does. */
    suspend fun bootstrap(vararg moreProducts: String) {
        transport.enqueue(200, ServerFixtures.bundleWithProducts(*moreProducts))
        client.ensureUser()
    }

    /** Buy through the sheet: Play delivers [purchase] for [productId]. */
    suspend fun buy(productId: String, purchase: Purchase): PurchaseResult =
        connector.purchaseFlow(productId) {
            play.deliver(BillingResponseCode.OK, listOf(purchase))
            FakePlayStore.result(BillingResponseCode.OK)
        }

    /** The uploads that reached the server (applyPurchases is token cccccccccccc). */
    fun uploads(): List<FakeTransport.Recorded> = transport.requests.filter { it.url.endsWith("/cccccccccccc") }

    /** The live reconnect monitor, if the connector is waiting for the network. */
    fun liveMonitor(): FakeReconnectMonitor? = monitors.lastOrNull { it.started && !it.stopped }

    /** Stop everything this rig scheduled, so nothing outlives the test. */
    fun close() = scope.cancel()
}

/** A [ReconnectMonitor] the test fires by hand. */
internal class FakeReconnectMonitor : ReconnectMonitor {
    override var onReconnect: (() -> Unit)? = null
    var started = false
    var stopped = false

    override fun start() {
        started = true
    }

    override fun stop() {
        stopped = true
    }

    fun reconnect() {
        onReconnect?.invoke()
    }
}
