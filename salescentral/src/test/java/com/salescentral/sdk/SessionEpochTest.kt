package com.salescentral.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every writer honours the session epoch: an answer to a request sent before an account switch
 * ([SalesClient.linkAccount]), a restore or a sign-out lands in a later session and must not
 * write that session's user, credits, retention, premium or subscription. Gated like
 * [LinkAccountTest]: the pre-switch request is on the wire, the switch completes, then its answer
 * arrives.
 */
class SessionEpochTest {

    private fun userJson(id: String, balance: Int = 5, tier: String = "free") =
        """{ "id": "$id", "premium": { "tier": "$tier" }, "credits": { "balance": $balance } }"""

    private val phoneSubscription = """{ "subscription": null, "premium": { "tier": "free" } }"""
    private val holderSubscription = """{ "subscription": null, "premium": { "tier": "pro" } }"""
    private val receipt = """{"platform":"google_play","purchaseToken":"tok-1"}"""

    /** A store bootstrapped as the phone's own user u1 (jwt-1, 100 credits, free). */
    private suspend fun bootstrappedStore(transport: FakeTransport): SalesStore {
        val store = SalesStore(TestFixtures.client(transport))
        transport.enqueue(200, TestFixtures.bundleJson(balance = 100))
        transport.enqueue(200, phoneSubscription)
        store.bootstrap(UserContext())
        assertEquals("u1", store.user.value!!.id)
        return store
    }

    /** linkAccount switches to the holder (5 credits, pro): its answer, its bundle refresh and its subscription read. */
    private suspend fun CoroutineScope.switchToHolder(transport: FakeTransport, store: SalesStore) {
        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueue(200, TestFixtures.bundleJson(userId = "holder", balance = 5).replace("jwt-1", "jwt-holder"))
        transport.enqueue(200, holderSubscription)
        withTimeout(10_000) { async(Dispatchers.Default) { store.linkAccount("id-tok") }.await() }
    }

    private fun waitFor(cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting")
            Thread.sleep(5)
        }
    }

    /**
     * Sends [call] (its request answered `status`/`body`), switches to the holder while it is on the
     * wire, then lets the answer land.
     */
    private suspend fun <T> CoroutineScope.answeredAfterSwitch(
        transport: FakeTransport,
        store: SalesStore,
        status: Int,
        body: String,
        call: suspend () -> T,
    ): Result<T> {
        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(status, body, gate)
        val sent = transport.requests.size + 1
        val stale = async(Dispatchers.Default) { runCatching { call() } }
        waitFor { transport.requests.size == sent }
        switchToHolder(transport, store)
        gate.complete(Unit)
        return withTimeout(10_000) { stale.await() }
    }

    /** The holder's session as the switch left it. */
    private fun assertHolderUntouched(store: SalesStore) {
        assertEquals("holder", store.client.currentUser!!.id)
        assertEquals(5, store.client.currentUser!!.credits.balance)
        assertEquals("holder", store.user.value!!.id)
        assertEquals(5, store.creditBalance)
        assertEquals("pro", store.tier)
        assertEquals("pro", store.subscription.value!!.premium.tier)
    }

    @Test
    fun `a spendCredits answered after a switch changes nothing`() = runBlocking {
        val transport = FakeTransport()
        val store = bootstrappedStore(transport)

        val result = answeredAfterSwitch(transport, store, 200, """{ "balance": 77, "locked": 0 }""") {
            store.spendCredits(1, "image_gen")
        }

        assertEquals("the caller still gets its answer", 77, result.getOrThrow().balance)
        assertHolderUntouched(store)
    }

    @Test
    fun `a subscription refresh answered after a switch changes nothing`() = runBlocking {
        val transport = FakeTransport()
        val store = bootstrappedStore(transport)

        answeredAfterSwitch(transport, store, 200, phoneSubscription) { store.refreshSubscription() }

        assertHolderUntouched(store)
    }

    @Test
    fun `the bootstrap's subscription read answered after a switch changes nothing`() = runBlocking {
        val transport = FakeTransport()
        val store = SalesStore(TestFixtures.client(transport))
        transport.enqueue(200, TestFixtures.bundleJson(balance = 100))
        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(200, phoneSubscription, gate)
        val bootstrap = async(Dispatchers.Default) { store.bootstrap(UserContext()) }
        waitFor { transport.requests.size == 2 }

        switchToHolder(transport, store)
        gate.complete(Unit)
        withTimeout(10_000) { bootstrap.await() }

        assertHolderUntouched(store)
    }

    @Test
    fun `a receipt upload answered after a switch keeps the holder`() = runBlocking {
        val transport = FakeTransport()
        val store = bootstrappedStore(transport)
        val applied = """{ "applied": [ { "ok": true, "transactionId": "tok-1" } ], "user": ${userJson("u1", 500, "pro")} }"""

        val result = answeredAfterSwitch(transport, store, 200, applied) { store.client.applyReceipts(listOf(receipt)) }

        assertTrue(result.getOrThrow().applied.single().ok)
        assertHolderUntouched(store)
    }

    @Test
    fun `the store's receipt upload answered after a switch keeps the holder`() = runBlocking {
        val transport = FakeTransport()
        val store = bootstrappedStore(transport)
        val applied = """{ "applied": [ { "ok": true, "transactionId": "tok-1" } ], "user": ${userJson("u1", 500, "free")} }"""
        // The upload's own subscription re-read is sent after the switch: the holder's.
        transport.responder = { req -> if (req.url.endsWith("/dddddddddddd") && transport.requests.size > 6) HttpTransport.Response(200, holderSubscription.toByteArray()) else null }

        answeredAfterSwitch(transport, store, 200, applied) { store.applyReceipt(receipt) }

        assertHolderUntouched(store)
    }

    @Test
    fun `a claimReward answered after a switch changes neither credits nor retention`() = runBlocking {
        val transport = FakeTransport()
        val store = bootstrappedStore(transport)
        val claimed = """
            {
              "granted": { "amount": 25, "bonus": 0, "total": 25, "streakDay": 2 },
              "retention": { "enabled": true, "available": false, "reason": "already_claimed" },
              "balance": 125,
              "locked": 0
            }
        """.trimIndent()

        val result = answeredAfterSwitch(transport, store, 200, claimed) { store.claimReward() }

        assertEquals(125, result.getOrThrow().credits.balance)
        assertHolderUntouched(store)
        assertNull(store.client.retentionStatus)
        assertNull(store.retention.value)
    }

    @Test
    fun `a promo redemption answered after a switch keeps the holder`() = runBlocking {
        val transport = FakeTransport()
        val store = bootstrappedStore(transport)
        val redeemed = """{ "ok": true, "redemption": { "id": "r1", "code": "CODE1234", "campaign": "launch", "credits": 100,
            "premium": null, "premiumSkipped": null, "redeemedAt": "2026-10-12T10:00:00.000Z" }, "user": ${userJson("u1", 200, "pro")} }"""

        val result = answeredAfterSwitch(transport, store, 200, redeemed) { store.redeemPromoCode("CODE1234") }

        assertTrue(result.getOrThrow() is PromoRedemptionResult.Redeemed)
        assertHolderUntouched(store)
    }

    @Test
    fun `retention in a pre-switch error body is not absorbed`() = runBlocking {
        val transport = FakeTransport()
        val store = bootstrappedStore(transport)
        val alreadyClaimed = """{ "error": "already_claimed", "retention": { "enabled": true, "available": false, "nextClaimAt": "2999-01-02T00:00:00Z" } }"""

        val result = answeredAfterSwitch(transport, store, 409, alreadyClaimed) { store.client.claimReward() }

        assertEquals("already_claimed", (result.exceptionOrNull() as SalesError.Http).code)
        assertNull(store.client.retentionStatus)
    }

    @Test
    fun `a bundle in flight before a restore cannot undo it`() = runBlocking {
        val transport = FakeTransport()
        val tokens = InMemoryTokenStore()
        val client = TestFixtures.client(transport, tokens)
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()

        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(200, TestFixtures.bundleJson().replace("jwt-1", "jwt-1b"), gate)
        val stale = async(Dispatchers.Default) { client.ensureUser() }
        waitFor { transport.requests.size == 2 }
        transport.enqueue(200, """{ "token": "jwt-restored", "user": ${userJson("owner")}, "restored": true }""")
        withTimeout(10_000) { async(Dispatchers.Default) { client.restorePurchases(receipts = listOf(receipt)) }.await() }
        gate.complete(Unit)
        withTimeout(10_000) { stale.await() }

        assertEquals("jwt-restored", tokens.read())
        assertEquals("owner", client.currentUser!!.id)
    }

    @Test
    fun `a bundle in flight before clearUser cannot bring the old session back`() = runBlocking {
        val transport = FakeTransport()
        val tokens = InMemoryTokenStore()
        val client = TestFixtures.client(transport, tokens)
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()

        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(200, TestFixtures.bundleJson().replace("jwt-1", "jwt-1b"), gate)
        val stale = async(Dispatchers.Default) { client.ensureUser() }
        waitFor { transport.requests.size == 2 }
        client.clearUser()
        gate.complete(Unit)
        withTimeout(10_000) { stale.await() }

        assertNull(tokens.read())
        assertNull(client.currentUser)
    }
}
