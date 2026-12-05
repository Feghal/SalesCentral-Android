package com.salescentral.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [SalesClient.linkAccount] / [SalesStore.linkAccount] against the server's `linkAccount` token
 * endpoint — `200 { ok, switched, token?, user }`, `401 invalid_firebase_token`.
 */
class LinkAccountTest {

    private fun userJson(id: String) =
        """{ "id": "$id", "premium": { "tier": "free" }, "credits": { "balance": 5 } }"""

    private val freeSubscription = """{ "subscription": null, "premium": { "tier": "free" } }"""

    private suspend fun bootstrapped(transport: FakeTransport, store: TokenStore = InMemoryTokenStore()): SalesClient {
        val client = TestFixtures.client(transport, store)
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()
        return client
    }

    @Test
    fun `not switched - posts the id token to the token and changes nothing`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)
        assertTrue(client.isAccountLinkAvailable)

        transport.enqueue(200, """{ "ok": true, "switched": false, "user": ${userJson("u1")} }""")
        val result = client.linkAccount("id-tok")

        val sent = transport.requests.last()
        assertTrue(sent.url.endsWith("/777777777777"))
        assertEquals("POST", sent.method)
        assertEquals("id-tok", JSONObject(sent.body!!).getString("firebaseIdToken"))
        assertEquals("jwt-1", sent.headers["x-user-token"])
        assertEquals("1", sent.headers["x-attest-unsupported"])
        assertEquals("jwt-1", store.read())
        assertFalse(result.switched)
        assertEquals("u1", result.user.id)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun `switched adopts the holder - token, user and a bundle refresh`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueue(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"))
        val result = client.linkAccount("id-tok")

        assertTrue(result.switched)
        assertEquals("holder", result.user.id)
        assertEquals("jwt-holder", store.read())
        assertEquals("holder", client.currentUser!!.id)
        val refresh = transport.requests.last()
        assertTrue(refresh.url.endsWith("/aaaaaaaaaaaa"))
        assertEquals("jwt-holder", refresh.headers["x-user-token"])
        assertFalse("the token never leaks through the result", result.toString().contains("jwt-holder"))
    }

    @Test
    fun `a failing bundle refresh after a switch does not undo it`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueueNetworkFailure()
        val result = client.linkAccount("id-tok")

        assertTrue(result.switched)
        assertEquals("jwt-holder", store.read())
        assertEquals("holder", client.currentUser!!.id)
    }

    @Test
    fun `a bound phone adopts the session the server returns after a sign-out`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        transport.enqueue(200, """{ "ok": true, "switched": false, "user": ${userJson("u1")} }""")
        assertFalse(client.linkAccount("google-g-tok").switched)

        transport.enqueue(
            200,
            """{ "ok": true, "switched": true, "token": "jwt-anon-holder", "user": ${userJson("anon-holder")} }""",
        )
        transport.enqueue(200, TestFixtures.bundleJson(userId = "anon-holder").replace("jwt-1", "jwt-anon-holder"))
        assertTrue(client.linkAccount("anon-tok").switched)

        assertEquals("jwt-anon-holder", store.read())
        assertEquals("anon-holder", client.currentUser!!.id)
        assertEquals("jwt-anon-holder", transport.requests.last().headers["x-user-token"])
    }

    @Test
    fun `401 invalid_firebase_token keeps the session`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        transport.enqueue(401, """{ "error": "invalid_firebase_token" }""")
        try {
            client.linkAccount("expired")
            fail("expected SalesError.Http")
        } catch (e: SalesError.Http) {
            assertEquals(401, e.status)
            assertEquals("invalid_firebase_token", e.code)
        }
        assertEquals("jwt-1", store.read())
        assertEquals("u1", client.currentUser!!.id)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun `409 sandbox_mismatch keeps the session`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        transport.enqueue(409, """{ "error": "sandbox_mismatch" }""")
        try {
            client.linkAccount("id-tok")
            fail("expected SalesError.Http")
        } catch (e: SalesError.Http) {
            assertEquals(409, e.status)
            assertEquals("sandbox_mismatch", e.code)
        }
        assertEquals("jwt-1", store.read())
        assertEquals("u1", client.currentUser!!.id)
    }

    @Test
    fun `switched without a token is a decoding error and changes nothing`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        transport.enqueue(200, """{ "ok": true, "switched": true, "user": ${userJson("holder")} }""")
        try {
            client.linkAccount("id-tok")
            fail("expected SalesError.Decoding")
        } catch (_: SalesError.Decoding) {
        }
        assertEquals("jwt-1", store.read())
        assertEquals("u1", client.currentUser!!.id)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun `without the token it throws InvalidState and sends nothing`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val config = SalesConfig("https://sales.example.com", "csk_test", TestFixtures.tokens.copy(linkAccount = null), store)
        val client = SalesClient(config, transport)
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()
        assertFalse(client.isAccountLinkAvailable)

        try {
            client.linkAccount("id-tok")
            fail("expected SalesError.InvalidState")
        } catch (e: SalesError.InvalidState) {
            assertNotNull(e.message)
        }
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun `without a user token it throws InvalidState and sends nothing`() = runTest {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        try {
            client.linkAccount("id-tok")
            fail("expected SalesError.InvalidState")
        } catch (_: SalesError.InvalidState) {
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `the store mirrors a switch and re-reads the subscription`() = runTest {
        val transport = FakeTransport()
        val store = SalesStore(TestFixtures.client(transport))
        transport.enqueue(200, TestFixtures.bundleJson())
        transport.enqueue(200, freeSubscription)
        store.bootstrap(UserContext())
        assertEquals("u1", store.user.value!!.id)

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueue(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"))
        transport.enqueue(200, """{ "subscription": null, "premium": { "tier": "pro" } }""")
        val result = store.linkAccount("id-tok")

        assertTrue(result.switched)
        assertEquals("holder", store.user.value!!.id)
        assertEquals("pro", store.subscription.value!!.premium.tier)
        assertTrue(transport.requests.last().url.endsWith("/dddddddddddd"))
    }

    @Test
    fun `a switch whose subscription re-read fails does not keep the previous identity's subscription`() = runTest {
        val transport = FakeTransport()
        val store = SalesStore(TestFixtures.client(transport))
        transport.enqueue(200, TestFixtures.bundleJson())
        transport.enqueue(200, """{ "subscription": null, "premium": { "tier": "pro" } }""")
        store.bootstrap(UserContext())
        assertEquals("pro", store.subscription.value!!.premium.tier)

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueue(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"))
        transport.enqueueNetworkFailure()
        assertTrue(store.linkAccount("id-tok").switched)

        assertNull("the phone's own subscription is not shown as the holder's", store.subscription.value)
        assertEquals("holder", store.user.value!!.id)
    }

    @Test
    fun `a JSON null token is absent - switched with it is a decoding error, a bundle with it writes nothing`() = runTest {
        val transport = FakeTransport()
        val tokens = InMemoryTokenStore()
        val client = bootstrapped(transport, tokens)

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": null, "user": ${userJson("holder")} }""")
        try {
            client.linkAccount("id-tok")
            fail("expected SalesError.Decoding")
        } catch (_: SalesError.Decoding) {
        }
        assertEquals("jwt-1", tokens.read())

        transport.enqueue(200, """{ "token": null, "user": ${userJson("u1")} }""")
        client.ensureUser()
        assertEquals("jwt-1", tokens.read())
    }

    @Test
    fun `a caller cancelled during the post-switch refresh is cancelled, the switch stands`() = runBlocking {
        val transport = FakeTransport()
        val tokens = InMemoryTokenStore()
        val client = bootstrapped(transport, tokens)

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"), gate)
        var returned = false
        val link = launch(Dispatchers.Default) {
            client.linkAccount("id-tok")
            returned = true
        }
        waitFor { transport.requests.size == 3 }
        link.cancel()
        withTimeout(10_000) { link.join() }
        gate.complete(Unit)

        assertFalse("linkAccount rethrows the cancellation instead of returning", returned)
        assertEquals("jwt-holder", tokens.read())
        assertEquals("holder", client.currentUser!!.id)
    }

    @Test
    fun `a store link cancelled after the switch landed shows the holder, not the previous identity`() = runBlocking {
        val transport = FakeTransport()
        val store = SalesStore(TestFixtures.client(transport))
        transport.enqueue(200, TestFixtures.bundleJson())
        transport.enqueue(200, """{ "subscription": null, "premium": { "tier": "pro" } }""")
        store.bootstrap(UserContext())
        assertEquals("pro", store.subscription.value!!.premium.tier)

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"), gate)
        val link = launch(Dispatchers.Default) { store.linkAccount("id-tok") }
        waitFor { transport.requests.size == 4 }
        link.cancel()
        withTimeout(10_000) { link.join() }
        gate.complete(Unit)

        assertEquals("the store follows the switch the client already made", "holder", store.user.value!!.id)
        assertNull("the phone's own subscription is not shown as the holder's", store.subscription.value)
    }

    private fun waitFor(cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting")
            Thread.sleep(5)
        }
    }

    @Test
    fun `a createOrFetchUser in flight before the switch cannot undo it`() = runBlocking {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(200, TestFixtures.bundleJson().replace("jwt-1", "jwt-1b"), gate)
        val stale = async(Dispatchers.Default) { client.ensureUser() }
        waitFor { transport.requests.size == 2 }

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueue(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"))
        val result = withTimeout(10_000) { async(Dispatchers.Default) { client.linkAccount("id-tok") }.await() }
        gate.complete(Unit)
        withTimeout(10_000) { stale.await() }

        assertEquals("the post-switch refresh is its own request", 4, transport.requests.size)
        assertEquals("jwt-holder", transport.requests.last().headers["x-user-token"])
        assertEquals("jwt-holder", store.read())
        assertEquals("holder", client.currentUser!!.id)
        assertEquals("holder", result.user.id)
    }

    @Test
    fun `a late 401 for a pre-switch request does not wipe the holder session`() = runBlocking {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(401, """{ "error": "invalid_token" }""", gate)
        val stale = async(Dispatchers.Default) { runCatching { client.ensureUser() } }
        waitFor { transport.requests.size == 2 }

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueue(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"))
        withTimeout(10_000) { async(Dispatchers.Default) { client.linkAccount("id-tok") }.await() }
        gate.complete(Unit)
        assertTrue(withTimeout(10_000) { stale.await() }.exceptionOrNull() is SalesError.Http)

        assertEquals("jwt-holder", store.read())
        assertEquals("holder", client.currentUser!!.id)
    }

    /** A store that parks the absorb path inside writeServerAnalyticsOnly, widening the old check-then-act gap. */
    private class BlockingStore(val inner: InMemoryTokenStore = InMemoryTokenStore()) : TokenStore by inner {
        @Volatile var armed = false
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun writeServerAnalyticsOnly(value: Boolean) {
            if (armed) {
                armed = false
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            inner.writeServerAnalyticsOnly(value)
        }
    }

    @Test
    fun `a switch landing while a stale bundle is being absorbed is not undone, even if the refresh fails`() = runBlocking {
        val transport = FakeTransport()
        val store = BlockingStore()
        val client = TestFixtures.client(transport, store)
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()

        transport.enqueue(200, TestFixtures.bundleJson(extras = """, "analyticsOnly": false""").replace("jwt-1", "jwt-1b"))
        store.armed = true
        val stale = async(Dispatchers.Default) { client.ensureUser() }
        assertTrue(store.entered.await(5, TimeUnit.SECONDS))

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.responder = { _ ->
            if (transport.requests.size == 4) {
                store.release.countDown()
                Thread.sleep(300)
                HttpTransport.Response(500, """{ "error": "boom" }""".toByteArray())
            } else {
                null
            }
        }
        val result = withTimeout(10_000) { async(Dispatchers.Default) { client.linkAccount("id-tok") }.await() }
        withTimeout(10_000) { stale.await() }

        assertEquals("jwt-holder", store.read())
        assertEquals("holder", client.currentUser!!.id)
        assertEquals("holder", result.user.id)
    }

    @Test
    fun `a 403 token_key_mismatch for a pre-switch request is thrown without a re-mint or a retry`() = runBlocking {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        val gate = CompletableDeferred<Unit>()
        transport.enqueueGated(403, """{ "error": "token_key_mismatch" }""", gate)
        val stale = async(Dispatchers.Default) { runCatching { client.spendCredits(1, "test") } }
        waitFor { transport.requests.size == 2 }

        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueue(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"))
        withTimeout(10_000) { async(Dispatchers.Default) { client.linkAccount("id-tok") }.await() }
        val before = transport.requests.size
        gate.complete(Unit)
        val error = withTimeout(10_000) { stale.await() }.exceptionOrNull()

        assertTrue(error is SalesError.Http && error.status == 403)
        assertEquals("no re-mint, no retry", before, transport.requests.size)
        assertEquals("jwt-holder", store.read())
        assertEquals("holder", client.currentUser!!.id)
    }
}
