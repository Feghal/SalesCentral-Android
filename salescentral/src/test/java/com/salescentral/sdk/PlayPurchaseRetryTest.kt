package com.salescentral.sdk

import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SDK 1.4.2 (audit I3): acknowledge / consume results are checked, and what
 * did not complete — an upload the server did not apply, an acknowledgement
 * Play refused — is retried while the app runs (on foreground, when the
 * network returns, on a backoff timer), bounded by Play's 3-day window, and
 * survives process death. Google: "acknowledge … within three days so that
 * the purchase isn't automatically refunded"; "call queryPurchasesAsync() in
 * your app's onResume()" (developer.android.com/google/play/billing/integrate).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayPurchaseRetryTest {

    private val weekly = ServerFixtures.WEEKLY
    private val tokens = ServerFixtures.TOKENS

    private fun rigTest(block: suspend TestScope.(BillingTestRig) -> Unit) = runTest {
        val rig = BillingTestRig(this)
        try {
            block(rig)
        } finally {
            rig.close()
        }
    }

    private fun applied(productId: String, token: String, alreadyProcessed: Boolean = false) =
        ServerFixtures.applyResponse(ServerFixtures.appliedOk(productId, token, alreadyProcessed = alreadyProcessed))

    private fun notApplied(code: String, productId: String, token: String) =
        ServerFixtures.applyResponse(ServerFixtures.rejected(code, productId, token))

    /** Observe (the launch sweep over an empty Play list), as start() does after bootstrap. */
    private fun TestScope.startObserving(rig: BillingTestRig) {
        rig.connector.startObserving()
        runCurrent()
    }

    private fun ledgerRecord(rig: BillingTestRig, token: String): PurchaseRecord? =
        rig.ledger.get(PurchaseLedger.key(token))

    // ------------------------------------------------------------------
    // Acknowledge / consume results are checked
    // ------------------------------------------------------------------

    @Test
    fun `a refused acknowledgement is retried within the call`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        rig.play.acknowledgeAnswers += BillingResponseCode.SERVICE_UNAVAILABLE

        val result = rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))

        assertTrue(result is PurchaseResult.Success)
        assertEquals(listOf("acknowledge:tok-1", "acknowledge:tok-1"), rig.play.acknowledgeCalls())
        assertEquals(PurchaseRecord.State.FINISHED, ledgerRecord(rig, "tok-1")?.state)
    }

    @Test
    fun `an acknowledgement that keeps failing is finished later, without a second upload`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        repeat(3) { rig.play.acknowledgeAnswers += BillingResponseCode.ERROR }

        val result = rig.buy(weekly, bought)

        assertTrue("the server applied it: the user has it", result is PurchaseResult.Success)
        assertEquals(3, rig.play.acknowledgeCalls().size)
        assertEquals(PurchaseRecord.State.APPLIED, ledgerRecord(rig, "tok-1")?.state)

        advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[0] + 1)
        runCurrent()

        assertEquals("acknowledged on the retry", 4, rig.play.acknowledgeCalls().size)
        assertEquals("never uploaded twice", 1, rig.uploads().size)
        assertEquals(PurchaseRecord.State.FINISHED, ledgerRecord(rig, "tok-1")?.state)
    }

    @Test
    fun `a consume lost to the network is retried when the network returns`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val pack = FakePlayStore.purchase(tokens, "tok-1")
        rig.play.own(ProductType.INAPP, pack)
        rig.transport.enqueue(200, applied(tokens, "tok-1"))
        repeat(3) { rig.play.consumeAnswers += BillingResponseCode.NETWORK_ERROR }

        rig.buy(tokens, pack)
        assertEquals(3, rig.play.consumeCalls().size)
        val monitor = rig.liveMonitor()
        assertNotNull("watching for the network", monitor)

        monitor!!.reconnect()
        runCurrent()

        assertEquals(4, rig.play.consumeCalls().size)
        assertEquals(1, rig.uploads().size)
        assertTrue("nothing left to wait for", monitor.stopped)
    }

    @Test
    fun `an acknowledge Play never answers is cut off after 20 s and finished later`() = rigTest { rig ->
        // Fix round 1, I-3: a hung call held the processing lock — and with it
        // every purchase's finish — for the life of the process.
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        rig.play.hangAcknowledges = 1

        val startedAt = currentTime
        val result = rig.buy(weekly, bought)

        assertTrue("applied: the user has it", result is PurchaseResult.Success)
        assertEquals("one try, not three: a hang is not retried in the call", PlayBillingConnector.PLAY_CALL_TIMEOUT_MS, currentTime - startedAt)
        assertEquals(PurchaseRecord.State.APPLIED, ledgerRecord(rig, "tok-1")?.state)

        advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[0] + 1)
        runCurrent()
        assertEquals(2, rig.play.acknowledgeCalls().size)
        assertEquals(PurchaseRecord.State.FINISHED, ledgerRecord(rig, "tok-1")?.state)
    }

    @Test
    fun `a purchase query Play never answers fails the sweep after 20 s, which backs off`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.hangQueries = true

        rig.connector.startObserving()
        advanceTimeBy(PlayBillingConnector.PLAY_CALL_TIMEOUT_MS * 2 + 1)
        runCurrent()

        assertEquals("both queries were cut off; no busy loop", 2, rig.play.calls.count { it.startsWith("queryPurchases") })
    }

    @Test
    fun `ITEM_NOT_OWNED ends the finish - nothing is left to acknowledge`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        rig.play.acknowledgeAnswers += BillingResponseCode.ITEM_NOT_OWNED

        rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))
        advanceTimeBy(24 * 3_600_000L)
        runCurrent()

        assertEquals(1, rig.play.acknowledgeCalls().size)
    }

    // ------------------------------------------------------------------
    // Not-applied uploads are retried while the app runs
    // ------------------------------------------------------------------

    @Test
    fun `a purchase that turned up while the app was away is processed on foreground`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        // A pending purchase completed while the app was in the background:
        // no listener callback, only Play's list knows.
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))
        rig.transport.enqueue(200, applied(weekly, "tok-1"))

        rig.connector.onForeground()
        runCurrent()

        assertEquals(1, rig.uploads().size)
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
        assertEquals(1, rig.observedApplied)
    }

    @Test
    fun `a purchase the server did not apply is uploaded again on a timer, then acknowledged`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, notApplied("verification_failed", weekly, "tok-1"))

        val thrown = runCatching { rig.buy(weekly, bought) }.exceptionOrNull()
        assertTrue(thrown is SalesError.ReceiptUpload)

        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[0] + 1)
        runCurrent()

        assertEquals(2, rig.uploads().size)
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
        assertEquals(1, rig.observedApplied)
    }

    @Test
    fun `foreground does not jump the backoff`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, notApplied("product_not_registered", weekly, "tok-1"))
        runCatching { rig.buy(weekly, bought) }

        advanceTimeBy(10_000)
        rig.connector.onForeground()
        runCurrent()

        assertEquals("each upload costs a Play Integrity token: no retry before the backoff", 1, rig.uploads().size)
    }

    @Test
    fun `the backoff grows between attempts`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        repeat(3) { rig.transport.enqueue(200, notApplied("verification_failed", weekly, "tok-1")) }
        runCatching { rig.buy(weekly, bought) }

        advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[0] + 1)
        runCurrent()
        assertEquals(2, rig.uploads().size)

        advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[1] - 1_000)
        runCurrent()
        assertEquals("the second wait is longer than the first", 2, rig.uploads().size)

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(3, rig.uploads().size)
    }

    @Test
    fun `a rejection only an operator or a new identity can fix is retried on a slow cadence`() = rigTest { rig ->
        // Fix round 1, M-3: each retry is a Play Integrity token; product_not_registered
        // waits for the operator, ~40 retries over 3 days only spent quota.
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        repeat(2) { rig.transport.enqueue(200, notApplied("product_not_registered", weekly, "tok-1")) }
        runCatching { rig.buy(weekly, bought) }

        advanceTimeBy(PlayBillingConnector.SLOW_RETRY_BACKOFF_MS[0] - 1_000)
        runCurrent()
        assertEquals("not on the 30 s / 2 min schedule", 1, rig.uploads().size)

        advanceTimeBy(1_000) // exactly the first slow wait
        runCurrent()
        assertEquals(2, rig.uploads().size)
        assertEquals(
            "the next wait is the slow one's second step",
            PlayBillingConnector.SLOW_RETRY_BACKOFF_MS[1],
            ledgerRecord(rig, "tok-1")!!.retryAtMs - currentTime,
        )
    }

    @Test
    fun `retry waits are jittered by up to 20 percent`() {
        assertEquals(30_000L, PlayBillingConnector.jittered(30_000, 0.5))
        assertEquals(24_000L, PlayBillingConnector.jittered(30_000, 0.0))
        assertEquals(35_999L, PlayBillingConnector.jittered(30_000, 0.99997))
    }

    @Test
    fun `the retry loop draws the jitter`() = runTest {
        val rig = BillingTestRig(this, random = { 0.0 }) // the earliest draw: 0.8 x the wait
        try {
            rig.bootstrap()
            rig.connector.startObserving()
            runCurrent()
            val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
            rig.play.own(ProductType.SUBS, bought)
            rig.transport.enqueue(200, notApplied("verification_failed", weekly, "tok-1"))
            runCatching { rig.buy(weekly, bought) }

            rig.transport.enqueue(200, applied(weekly, "tok-1"))
            advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[0] * 8 / 10 + 1)
            runCurrent()

            assertEquals(2, rig.uploads().size)
        } finally {
            rig.close()
        }
    }

    @Test
    fun `an upload lost to the network is retried as soon as the network returns`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueueNetworkFailure()

        val thrown = runCatching { rig.buy(weekly, bought) }.exceptionOrNull()
        assertTrue((thrown as SalesError.ReceiptUpload).cause is SalesError.Network)

        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        advanceTimeBy(5_000)
        rig.liveMonitor()!!.reconnect()
        runCurrent()

        assertEquals("not held back by the backoff", 2, rig.uploads().size)
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
        assertNull("nothing left waiting for the network", rig.liveMonitor())
    }

    @Test
    fun `a Play Integrity quota error does not wait for the network`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        // The attested upload could not get a Play Integrity token: over quota.
        rig.transport.responder = { req ->
            if (req.url.endsWith("/cccccccccccc")) throw SalesError.Network("play_integrity: TOO_MANY_REQUESTS (-8): quota", integrityErrorCode = -8) else null
        }

        runCatching { rig.buy(weekly, bought) }

        assertEquals("backoff only: a reconnect does not lift a quota", null, rig.liveMonitor())
        assertEquals(false, ledgerRecord(rig, "tok-1")?.waitsForNetwork)
    }

    @Test
    fun `retries stop once Play's 3-day window has passed`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        repeat(200) { rig.transport.enqueue(200, notApplied("product_not_registered", weekly, "tok-1")) }
        runCatching { rig.buy(weekly, bought) }

        advanceTimeBy(PlayBillingConnector.ACK_WINDOW_MS + 3_600_000)
        runCurrent()
        val uploadsInWindow = rig.uploads().size
        assertTrue("retried while the window was open ($uploadsInWindow)", uploadsInWindow > 5)
        assertEquals(PurchaseRecord.State.GIVEN_UP, ledgerRecord(rig, "tok-1")?.state)

        advanceTimeBy(12 * 3_600_000L)
        rig.connector.onForeground()
        runCurrent()
        assertEquals("Play refunds it now; nothing more to try", uploadsInWindow, rig.uploads().size)
    }

    @Test
    fun `a rejection for good is never uploaded again`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, notApplied("expired_transaction", weekly, "tok-1"))

        assertEquals(PurchaseResult.NotEntitled("expired_transaction"), rig.buy(weekly, bought))
        advanceTimeBy(24 * 3_600_000L)
        rig.connector.onForeground()
        runCurrent()

        assertEquals(1, rig.uploads().size)
        assertTrue("left for Google to refund", rig.play.acknowledgeCalls().isEmpty())
    }

    @Test
    fun `a rejection the server calls final is never uploaded again (1_6_3)`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("verification_failed", weekly, "tok-1", retryable = false)))

        assertEquals(PurchaseResult.NotEntitled("verification_failed"), rig.buy(weekly, bought))
        advanceTimeBy(24 * 3_600_000L)
        rig.connector.onForeground()
        runCurrent()

        assertEquals("not retried within Play's window", 1, rig.uploads().size)
        assertEquals(PurchaseRecord.State.GIVEN_UP, ledgerRecord(rig, "tok-1")?.state)
        assertEquals(true, ledgerRecord(rig, "tok-1")?.terminal)
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
    }

    // ------------------------------------------------------------------
    // Process death
    // ------------------------------------------------------------------

    @Test
    fun `after a restart a rejection the server called final stays given up, and a re-buy is answered without an upload`() = runTest {
        val first = BillingTestRig(this)
        first.bootstrap()
        val pack = FakePlayStore.purchase(tokens, "tok-1")
        first.play.own(ProductType.INAPP, pack)
        first.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("verification_failed", tokens, "tok-1", retryable = false)))
        assertEquals(PurchaseResult.NotEntitled("verification_failed"), first.buy(tokens, pack))
        first.close()

        val next = BillingTestRig(this, ledger = first.ledger, play = first.play)
        next.bootstrap()
        next.connector.startObserving()
        runCurrent()
        assertEquals(0, next.uploads().size)
        assertEquals(PurchaseResult.NotEntitled("verification_failed"), next.buy(tokens, pack))
        assertEquals("the ledger answers: no upload, no Play Integrity token", 0, next.uploads().size)
        assertTrue(next.play.consumeCalls().isEmpty())
        next.close()
    }

    @Test
    fun `after a restart an applied purchase is acknowledged without a second upload`() = runTest {
        val first = BillingTestRig(this)
        first.bootstrap()
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        first.play.own(ProductType.SUBS, bought)
        first.transport.enqueue(200, applied(weekly, "tok-1"))
        repeat(3) { first.play.acknowledgeAnswers += BillingResponseCode.ERROR }
        first.buy(weekly, bought)
        first.close() // the process dies

        val next = BillingTestRig(this, ledger = first.ledger, play = first.play)
        next.bootstrap()
        next.connector.startObserving()
        runCurrent()

        assertEquals("no upload in the new process", 0, next.uploads().size)
        assertEquals(4, next.play.acknowledgeCalls().size)
        next.close()
    }

    @Test
    fun `after a restart a rejection for good stays given up`() = runTest {
        val first = BillingTestRig(this)
        first.bootstrap()
        val pack = FakePlayStore.purchase(tokens, "tok-1")
        first.play.own(ProductType.INAPP, pack)
        first.transport.enqueue(200, notApplied("revoked_transaction", tokens, "tok-1"))
        first.buy(tokens, pack)
        first.close()

        val next = BillingTestRig(this, ledger = first.ledger, play = first.play)
        next.bootstrap()
        next.connector.startObserving()
        runCurrent()

        assertEquals(0, next.uploads().size)
        assertTrue(next.play.consumeCalls().isEmpty())
        next.close()
    }

    @Test
    fun `after a restart the backoff carries over`() = runTest {
        val first = BillingTestRig(this)
        first.bootstrap()
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        first.play.own(ProductType.SUBS, bought)
        first.transport.enqueue(200, notApplied("verification_failed", weekly, "tok-1"))
        runCatching { first.buy(weekly, bought) }
        first.close()

        advanceTimeBy(5_000)
        val next = BillingTestRig(this, ledger = first.ledger, play = first.play)
        next.bootstrap()
        next.connector.startObserving()
        runCurrent()
        assertEquals("still inside the backoff", 0, next.uploads().size)

        next.transport.enqueue(200, applied(weekly, "tok-1"))
        advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[0])
        runCurrent()
        assertEquals(1, next.uploads().size)
        assertEquals(listOf("acknowledge:tok-1"), next.play.acknowledgeCalls())
        next.close()
    }

    // ------------------------------------------------------------------
    // What the sweep picks up
    // ------------------------------------------------------------------

    @Test
    fun `a token pack Play lists as acknowledged but not consumed is consumed`() = rigTest { rig ->
        rig.bootstrap()
        // Acknowledged by someone else (the server's backstop acknowledge) but
        // never consumed: it would block buying the same pack again.
        rig.play.own(ProductType.INAPP, FakePlayStore.purchase(tokens, "tok-1", acknowledged = true))

        rig.connector.startObserving()
        runCurrent()

        assertEquals(listOf("consume:tok-1"), rig.play.consumeCalls())
        assertEquals("the server acknowledges only what it applied: no upload needed", 0, rig.uploads().size)
        assertEquals("the stale balance is refreshed", 1, rig.observedApplied)
    }

    @Test
    fun `an acknowledged subscription is left alone`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-1", acknowledged = true, autoRenewing = true))

        rig.connector.startObserving()
        runCurrent()

        assertEquals(0, rig.uploads().size)
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
    }

    @Test
    fun `a finished purchase is not uploaded again while Play's cache lags`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        rig.play.staleCache = true
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        rig.buy(weekly, bought)

        rig.connector.onForeground()
        runCurrent()

        assertEquals("no second grant attempt", 1, rig.uploads().size)
        assertEquals("finishing only is tried again while Play lists it unfinished", 2, rig.play.acknowledgeCalls().size)
    }

    @Test
    fun `the sweep never uploads a purchase while purchase() is uploading it`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        val gate = CompletableDeferred<Unit>()
        rig.transport.enqueueGated(200, applied(weekly, "tok-1"), gate)

        val buying = async { rig.buy(weekly, bought) }
        runCurrent()
        assertEquals("purchase() is mid-upload", 1, rig.uploads().size)
        rig.connector.onForeground()
        runCurrent()
        assertEquals("the sweep waits its turn", 1, rig.uploads().size)

        gate.complete(Unit)
        assertTrue(buying.await() is PurchaseResult.Success)
        runCurrent()

        assertEquals(1, rig.uploads().size)
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
    }

    @Test
    fun `a purchase made before observing started is still retried while the app runs`() = rigTest { rig ->
        // No start() bootstrap succeeded (say both launch attempts failed), but a
        // user exists — the app refreshed through store.bootstrap() / ensureUser.
        rig.bootstrap()
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, notApplied("verification_failed", weekly, "tok-1"))

        val thrown = runCatching { rig.buy(weekly, bought) }.exceptionOrNull()
        assertTrue(thrown is SalesError.ReceiptUpload)

        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[0] + 1)
        runCurrent()

        assertEquals(2, rig.uploads().size)
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
    }

    // ------------------------------------------------------------------
    // Fix round 1, M-2 / M-7: finishing goes on while Play lists it unfinished
    // ------------------------------------------------------------------

    @Test
    fun `a stale ITEM_NOT_OWNED does not strand an applied purchase`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        // Play's cache: "not owned" — yet it still lists the purchase unacknowledged.
        rig.play.acknowledgeAnswers += BillingResponseCode.ITEM_NOT_OWNED
        rig.buy(weekly, bought)

        rig.connector.onForeground()
        runCurrent()

        assertEquals("acknowledged on the next sweep, no upload", 2, rig.play.acknowledgeCalls().size)
        assertEquals(1, rig.uploads().size)
        assertTrue(rig.play.owned[ProductType.SUBS]!!.single().isAcknowledged)
    }

    @Test
    fun `an applied purchase is still finished after the 3-day window, without spinning`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        repeat(200) { rig.play.acknowledgeAnswers += BillingResponseCode.DEVELOPER_ERROR }
        rig.buy(weekly, bought)

        advanceTimeBy(PlayBillingConnector.ACK_WINDOW_MS + 3_600_000)
        runCurrent()
        val attempts = rig.play.acknowledgeCalls().size
        assertTrue("backed off, not a busy loop ($attempts)", attempts in 20..60)
        assertEquals("never given up while applied", PurchaseRecord.State.APPLIED, ledgerRecord(rig, "tok-1")?.state)

        rig.play.acknowledgeAnswers.clear()
        rig.connector.onForeground()
        runCurrent()
        assertEquals(PurchaseRecord.State.FINISHED, ledgerRecord(rig, "tok-1")?.state)
        assertEquals("no upload ever again", 1, rig.uploads().size)
    }

    @Test
    fun `a pack the server acknowledged is consumed whatever the local record says`() = rigTest { rig ->
        rig.bootstrap()
        // Our uploads failed until the window passed; meanwhile the server applied
        // the pack from Google's notification and acknowledged it.
        rig.ledger.put(
            PurchaseLedger.key("tok-1"),
            PurchaseRecord(tokens, PurchaseRecord.State.GIVEN_UP, firstSeenAtMs = 0, lastError = PlayBillingConnector.ACK_WINDOW_PASSED),
        )
        rig.ledger.put(
            PurchaseLedger.key("tok-2"),
            PurchaseRecord(tokens, PurchaseRecord.State.NOT_APPLIED, firstSeenAtMs = 0, failures = 4, retryAtMs = 3_600_000),
        )
        rig.play.own(ProductType.INAPP, FakePlayStore.purchase(tokens, "tok-1", acknowledged = true))
        rig.play.own(ProductType.INAPP, FakePlayStore.purchase(tokens, "tok-2", acknowledged = true))

        rig.connector.startObserving()
        runCurrent()

        assertEquals(listOf("consume:tok-1", "consume:tok-2"), rig.play.consumeCalls())
        assertEquals("acknowledged means applied: no upload", 0, rig.uploads().size)
    }

    @Test
    fun `a pass an older SDK acknowledged is left alone`() = rigTest { rig ->
        // SDK <= 1.4.1 acknowledged non-renewing passes. Consuming one now would make
        // it unrestorable, and re-uploading it could grant it again.
        rig.bootstrap()
        rig.play.own(ProductType.INAPP, FakePlayStore.purchase(ServerFixtures.PASS, "tok-old", acknowledged = true))

        rig.connector.startObserving()
        runCurrent()

        assertTrue(rig.play.consumeCalls().isEmpty())
        assertEquals(0, rig.uploads().size)
    }

    @Test
    fun `a pass this SDK applied is consumed even once the server acknowledged it`() = rigTest { rig ->
        rig.bootstrap()
        rig.ledger.put(PurchaseLedger.key("tok-pass"), PurchaseRecord(ServerFixtures.PASS, PurchaseRecord.State.APPLIED, firstSeenAtMs = 0))
        rig.play.own(ProductType.INAPP, FakePlayStore.purchase(ServerFixtures.PASS, "tok-pass", acknowledged = true))

        rig.connector.startObserving()
        runCurrent()

        assertEquals(listOf("consume:tok-pass"), rig.play.consumeCalls())
        assertEquals(0, rig.uploads().size)
    }

    @Test
    fun `nothing is swept before observing starts`() = rigTest { rig ->
        rig.connector.onForeground()
        runCurrent()

        assertTrue(rig.play.calls.isEmpty())
    }

    @Test
    fun `a Play connection failure at launch is retried on the next foreground`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))
        var connects = 0
        rig.play.ready = { if (connects++ == 0) throw SalesError.Network("Play Billing connection failed") }

        rig.connector.startObserving()
        runCurrent()
        assertEquals(0, rig.uploads().size)

        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        rig.connector.onForeground()
        runCurrent()

        assertEquals(1, rig.uploads().size)
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
    }

    @Test
    fun `a sweep that cannot list Play's purchases backs off instead of spinning`() = rigTest { rig ->
        rig.bootstrap()
        // A due retry from an earlier run, and Play failing to list subscriptions.
        rig.ledger.put(
            PurchaseLedger.key("tok-1"),
            PurchaseRecord(weekly, PurchaseRecord.State.NOT_APPLIED, firstSeenAtMs = 0, failures = 1, retryAtMs = 0),
        )
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))
        rig.play.purchasesQueryCode[ProductType.SUBS] = BillingResponseCode.SERVICE_UNAVAILABLE

        rig.connector.startObserving()
        advanceTimeBy(60_000)
        runCurrent()

        val sweeps = rig.play.calls.count { it == "queryPurchases:subs" }
        assertTrue("one sweep, then one retry after the backoff — not a tight loop ($sweeps)", sweeps in 1..2)

        // Play recovers: the next sweep goes through and the purchase is applied.
        rig.play.purchasesQueryCode.remove(ProductType.SUBS)
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        rig.connector.onForeground()
        runCurrent()
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
    }

    @Test
    fun `Play unreachable at launch is tried again after the backoff, pending record or not`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))
        var connects = 0
        rig.play.ready = { if (connects++ == 0) throw SalesError.Network("Play Billing connection timed out") }
        rig.transport.enqueue(200, applied(weekly, "tok-1"))

        rig.connector.startObserving()
        runCurrent()
        assertEquals(0, rig.uploads().size)

        advanceTimeBy(PlayBillingConnector.RETRY_BACKOFF_MS[0] + 1)
        runCurrent()

        assertEquals(1, rig.uploads().size)
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
    }

    @Test
    fun `shutdown stops the retries`() = rigTest { rig ->
        rig.bootstrap()
        startObserving(rig)
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.play.own(ProductType.SUBS, bought)
        rig.transport.enqueue(200, notApplied("verification_failed", weekly, "tok-1"))
        runCatching { rig.buy(weekly, bought) }

        rig.connector.shutdown()
        advanceTimeBy(24 * 3_600_000L)
        runCurrent()

        assertEquals(1, rig.uploads().size)
        assertTrue(rig.play.calls.contains("shutdown"))
        assertFalse(rig.liveMonitor() != null)
    }
}
