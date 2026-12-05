package com.salescentral.sdk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * Asserted calls with device attestation on — the Android port of the Swift
 * SDK's 130fbfa (asserted calls take turns; identical createOrFetchUser calls
 * share one request; the attest key is kept on transient errors), audit I1.
 *
 * On Android the "key" is a locally minted UUID registered once with the
 * server (Play Integrity has no hardware key handle), so no failure to sign
 * on the device can mean the key went bad: only the server's
 * `401 unknown_attest_key` replaces it, or a [DeviceAttestService] that
 * throws [AttestKeyInvalidatedException] for a hardware key it lost.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AttestTest {

    /** A [DeviceAttestService] that signs (or fails) as scripted and counts what it is asked. */
    private class MockAttestService : DeviceAttestService {
        override val isSupported = true
        override val platform = "play_integrity"
        val generatedKeys = Collections.synchronizedList(mutableListOf<String>())
        val assertionKeyIds = Collections.synchronizedList(mutableListOf<String>())
        var inFlight = 0
        var maxInFlight = 0
        var assertionLatencyMs = 0L
        /** keyId, 0-based attempt on that key → the error to throw, or null to sign. */
        var assertionError: (String, Int) -> Exception? = { _, _ -> null }
        /** Runs inside [deleteDeviceKey] — a test can park a discard there. */
        var onDeleteDeviceKey: suspend (String) -> Unit = {}

        override suspend fun deleteDeviceKey(keyId: String) = onDeleteDeviceKey(keyId)

        override suspend fun generateKey(): String = "new-key-${generatedKeys.size + 1}".also { generatedKeys += it }
        override suspend fun attestKey(keyId: String, clientDataHash: ByteArray): ByteArray = "attestation-$keyId".toByteArray()

        override suspend fun generateAssertion(keyId: String, clientDataHash: ByteArray): ByteArray {
            val attempt = synchronized(this) {
                inFlight++
                maxInFlight = maxOf(maxInFlight, inFlight)
                assertionKeyIds.count { it == keyId }.also { assertionKeyIds += keyId }
            }
            try {
                if (assertionLatencyMs > 0) delay(assertionLatencyMs)
                assertionError(keyId, attempt)?.let { throw it }
                return "assertion-$keyId".toByteArray()
            } finally {
                synchronized(this) { inFlight-- }
            }
        }
    }

    /** Answers by endpoint token; records every request; tracks overlapping asserted requests. */
    private class StubServer : HttpTransport {
        val seen = Collections.synchronizedList(mutableListOf<FakeTransport.Recorded>())
        val routes = mutableMapOf(
            "aaaaaaaaaaaa" to (200 to TestFixtures.bundleJson()), // createOrFetchUser
            "eeeeeeeeeeee" to (200 to """{ "balance": 5, "locked": 0 }"""), // spendCredits
            "222222222222" to (200 to """{ "challenge": "Y2hhbGxlbmdl" }"""), // attestChallenge
            "333333333333" to (200 to """{ "ok": true }"""), // attestKey
        )
        /** Consulted first; null falls through to [routes]. */
        var handler: (FakeTransport.Recorded) -> Pair<Int, String>? = { null }
        var latencyMs: (FakeTransport.Recorded) -> Long = { 0 }
        private var assertedInFlight = 0
        var maxAssertedInFlight = 0

        fun calls(token: String) = seen.filter { it.url.endsWith("/$token") }

        override suspend fun execute(url: String, method: String, headers: Map<String, String>, body: ByteArray?): HttpTransport.Response {
            val rec = FakeTransport.Recorded(url, method, headers, body?.decodeToString())
            seen += rec
            val asserted = headers.containsKey("x-attest-assertion")
            if (asserted) synchronized(this) { assertedInFlight++; maxAssertedInFlight = maxOf(maxAssertedInFlight, assertedInFlight) }
            try {
                latencyMs(rec).takeIf { it > 0 }?.let { delay(it) }
                val (status, json) = handler(rec) ?: routes[url.substringAfterLast('/')] ?: (404 to """{"ok":false,"error":"not_found"}""")
                return HttpTransport.Response(status, json.toByteArray())
            } finally {
                if (asserted) synchronized(this) { assertedInFlight-- }
            }
        }
    }

    private class Rig(test: TestScope, storedKey: String? = "stored-key", token: String? = "user-jwt") {
        val store = InMemoryTokenStore(initial = token).apply { storedKey?.let { writeAttestKeyId(it) } }
        val attest = MockAttestService()
        val server = StubServer()
        val scope = CoroutineScope(StandardTestDispatcher(test.testScheduler) + SupervisorJob())
        val client = SalesClient(TestFixtures.config(store), server, attestService = attest).also {
            it.requestScope = scope
        }

        fun close() = scope.cancel()
    }

    private fun rigTest(storedKey: String? = "stored-key", block: suspend TestScope.(Rig) -> Unit) = runTest {
        val rig = Rig(this, storedKey)
        try {
            block(rig)
        } finally {
            rig.close()
        }
    }

    // ------------------------------------------------------------------
    // Asserted calls take turns
    // ------------------------------------------------------------------

    @Test
    fun `concurrent asserted calls are signed and sent one at a time`() = rigTest { rig ->
        rig.attest.assertionLatencyMs = 20
        rig.server.latencyMs = { if (it.headers.containsKey("x-attest-assertion")) 50 else 0 }

        listOf(
            async { rig.client.spendCredits(1, "a") },
            async { rig.client.ensureUser() },
            async { rig.client.setUserProperty("plan", SalesPropertyValue.of("pro")) },
            async { rig.client.spendCredits(1, "b") },
        ).awaitAll()

        assertEquals("never two integrity requests at once", 1, rig.attest.maxInFlight)
        assertEquals("never two asserted requests on the wire at once", 1, rig.server.maxAssertedInFlight)
        assertEquals(4, rig.attest.assertionKeyIds.size)
    }

    @Test
    fun `redeemPromoCode is an asserted call`() = rigTest { rig ->
        rig.server.routes["666666666666"] = 200 to """{ "ok": false, "error": "code_expired" }"""

        val result = rig.client.redeemPromoCode("LAUNCH50")

        assertTrue(result is PromoRedemptionResult.Rejected)
        val sent = rig.server.calls("666666666666").single()
        assertTrue("signed with the device attestation", sent.headers.containsKey("x-attest-assertion"))
        assertEquals("stored-key", sent.headers["x-attest-key-id"])
        assertEquals(listOf("stored-key"), rig.attest.assertionKeyIds)
    }

    @Test
    fun `calls queued behind a token_key_mismatch keep the user token they were made with`() = rigTest { rig ->
        rig.attest.assertionLatencyMs = 20
        var spends = 0
        rig.server.handler = { req ->
            when {
                req.url.endsWith("/eeeeeeeeeeee") && req.headers["x-user-token"] == null ->
                    401 to """{ "ok": false, "error": "user_token_required" }"""
                req.url.endsWith("/eeeeeeeeeeee") && spends++ == 0 ->
                    403 to """{ "ok": false, "error": "token_key_mismatch" }"""
                else -> null
            }
        }

        val first = async { runCatching { rig.client.spendCredits(1, "first") } }
        delay(5) // the first spend takes its turn; the rest queue behind it
        val property = async { runCatching { rig.client.setUserProperty("plan", SalesPropertyValue.of("pro")) } }
        val second = async { runCatching { rig.client.spendCredits(1, "second") } }

        assertTrue(first.await().isSuccess)
        assertTrue(property.await().isSuccess)
        assertTrue(second.await().isSuccess)
        val tokenless = rig.server.calls("aaaaaaaaaaaa").filter { it.headers["x-user-token"] == null }
        assertEquals("the re-mint went out, once", 1, tokenless.size)
        assertTrue("only the clientId re-mint goes out tokenless", tokenless.single().body!!.contains("clientId"))
    }

    // ------------------------------------------------------------------
    // Identical createOrFetchUser calls share one request
    // ------------------------------------------------------------------

    @Test
    fun `concurrent identical user fetches share one request, one challenge, one assertion`() = rigTest { rig ->
        rig.attest.assertionLatencyMs = 50
        rig.server.routes["aaaaaaaaaaaa"] = 200 to TestFixtures.bundleJson(
            extras = """, "paywalls": [ { "key": "main", "name": "Main", "productIds": ["p1"] } ]""",
        )

        listOf(
            async { rig.client.ensureUser(UserContext()) },
            async { rig.client.ensureUser(UserContext()) },
            async { rig.client.refreshConfig() },
            async { rig.client.refreshConfig() },
            async { rig.client.paywall("main") },
        ).awaitAll()

        assertEquals("one createOrFetchUser", 1, rig.server.calls("aaaaaaaaaaaa").size)
        assertEquals("one challenge", 1, rig.server.calls("222222222222").size)
        assertEquals("one Play Integrity token", 1, rig.attest.assertionKeyIds.size)
    }

    @Test
    fun `user fetches with different bodies are not merged`() = rigTest { rig ->
        rig.attest.assertionLatencyMs = 50

        listOf(
            async { rig.client.ensureUser(UserContext()) },
            async { rig.client.updateContext(UserContext(push = PushContext(token = "fcm-abc123"))) },
        ).awaitAll()

        val creates = rig.server.calls("aaaaaaaaaaaa")
        assertEquals("a call carrying its own context is never folded into another", 2, creates.size)
        assertTrue(creates.any { it.body!!.contains("fcm-abc123") })
    }

    @Test
    fun `a token_key_mismatch on ensureUser recovers without waiting on itself`() = rigTest { rig ->
        var creates = 0
        rig.server.handler = { req ->
            if (req.url.endsWith("/aaaaaaaaaaaa") && creates++ == 0) 403 to """{ "ok": false, "error": "token_key_mismatch" }""" else null
        }

        val user = rig.client.ensureUser(UserContext())

        assertEquals("u1", user.id)
        assertEquals("rejected call, tokenless re-mint, retried call", 3, rig.server.calls("aaaaaaaaaaaa").size)
        assertEquals("jwt-1", rig.store.read())
    }

    // ------------------------------------------------------------------
    // The key is kept unless it is really unusable
    // ------------------------------------------------------------------

    @Test
    fun `a failure to sign keeps the stored key and surfaces the error`() = rigTest { rig ->
        val failure = SalesError.Network("play_integrity: TOO_MANY_REQUESTS (-8)")
        rig.attest.assertionError = { _, _ -> failure }

        val thrown = runCatching { rig.client.ensureUser(UserContext()) }.exceptionOrNull()

        assertTrue("the real error, not a re-attest: $thrown", thrown is SalesError.Network && thrown.message == failure.message)
        assertEquals("no new key", 0, rig.attest.generatedKeys.size)
        assertEquals("stored-key", rig.store.readAttestKeyId())
        assertTrue("nothing registered", rig.server.calls("333333333333").isEmpty())
        assertTrue("nothing sent without an assertion", rig.server.calls("aaaaaaaaaaaa").isEmpty())
        assertEquals("user-jwt", rig.store.read())
    }

    @Test
    fun `a service that reports its key invalidated gets one new key`() = rigTest { rig ->
        rig.attest.assertionError = { keyId, _ ->
            if (keyId == "stored-key") AttestKeyInvalidatedException("hardware key gone") else null
        }

        rig.client.ensureUser(UserContext())

        assertEquals(listOf("new-key-1"), rig.attest.generatedKeys)
        assertEquals("new-key-1", rig.store.readAttestKeyId())
        assertEquals(1, rig.server.calls("333333333333").size)
        assertEquals("new-key-1", rig.server.calls("aaaaaaaaaaaa").single().headers["x-attest-key-id"])
    }

    @Test
    fun `the server not knowing the key registers a new one and retries once`() = rigTest { rig ->
        var answered = 0
        rig.server.handler = { req ->
            if (req.url.endsWith("/aaaaaaaaaaaa") && answered++ == 0) 401 to """{ "ok": false, "error": "unknown_attest_key" }""" else null
        }

        rig.client.ensureUser(UserContext())

        assertEquals(listOf("new-key-1"), rig.attest.generatedKeys)
        val creates = rig.server.calls("aaaaaaaaaaaa")
        assertEquals(listOf("stored-key", "new-key-1"), creates.map { it.headers["x-attest-key-id"] })
        assertEquals("an attest error is not a session error: the retry keeps the user token", "user-jwt", creates[1].headers["x-user-token"])
    }

    @Test
    fun `the unknown_attest_key retry stays in the session it was sent in`() = rigTest { rig ->
        rig.client.ensureUser(UserContext())
        assertEquals("jwt-1", rig.store.read())
        var spends = 0
        rig.server.handler = { req ->
            if (req.url.endsWith("/eeeeeeeeeeee") && spends++ == 0) 401 to """{ "ok": false, "error": "unknown_attest_key" }""" else null
        }
        rig.server.routes["eeeeeeeeeeee"] = 200 to """{ "balance": 99, "locked": 0 }"""
        rig.server.routes["777777777777"] = 200 to
            """{ "ok": true, "switched": true, "token": "jwt-holder", "user": { "id": "holder", "premium": { "tier": "free" }, "credits": { "balance": 5 } } }"""
        rig.server.routes["aaaaaaaaaaaa"] = 200 to TestFixtures.bundleJson(userId = "holder", balance = 5).replace("jwt-1", "jwt-holder")
        // The spend's 401 parks it while it discards the key; the account switch lands meanwhile.
        val discarding = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.attest.onDeleteDeviceKey = { discarding.await() }

        val spend = async { runCatching { rig.client.spendCredits(1, "x") } }
        runCurrent()
        assertTrue(rig.client.linkAccount("id-tok").switched)
        discarding.complete(Unit)
        assertEquals(99, spend.await().getOrThrow().balance)

        val tries = rig.server.calls("eeeeeeeeeeee")
        assertEquals(2, tries.size)
        assertEquals("the retry carries the token it was first sent with", listOf("jwt-1", "jwt-1"), tries.map { it.headers["x-user-token"] })
        assertEquals("jwt-holder", rig.store.read())
        assertEquals("holder", rig.client.currentUser!!.id)
        assertEquals("the pre-switch spend does not write the holder's credits", 5, rig.client.currentUser!!.credits.balance)
    }

    @Test
    fun `a bad verdict keeps the session and the key`() = rigTest { rig ->
        // The server decoded the integrity token and the device failed
        // PLAY_RECOGNIZED / MEETS_DEVICE_INTEGRITY (utils/playIntegrity.js).
        rig.server.routes["eeeeeeeeeeee"] = 401 to """{ "ok": false, "error": "invalid_assertion" }"""

        val thrown = runCatching { rig.client.spendCredits(1, "x") }.exceptionOrNull()

        assertEquals("invalid_assertion", (thrown as SalesError.Http).code)
        assertEquals("user-jwt", rig.store.read())
        assertEquals("stored-key", rig.store.readAttestKeyId())
        assertEquals(0, rig.attest.generatedKeys.size)
    }

    @Test
    fun `first launch registers one key for concurrent callers`() = rigTest(storedKey = null) { rig ->
        listOf(
            async { rig.client.ensureUser(UserContext()) },
            async { rig.client.spendCredits(1, "a") },
        ).awaitAll()

        assertEquals(listOf("new-key-1"), rig.attest.generatedKeys)
        assertEquals(1, rig.server.calls("333333333333").size)
        assertEquals(
            "attestation registered with the platform",
            "play_integrity",
            JSONObject(rig.server.calls("333333333333").single().body!!).getString("platform"),
        )
    }

    // ------------------------------------------------------------------
    // start() names the real bootstrap failure
    // ------------------------------------------------------------------

    @Test
    fun `the bootstrap failure is named, and only a transport error says offline`() {
        assertTrue(SalesCentral.bootstrapFailureMessage(SalesError.Network("Unable to resolve host")).contains("likely offline"))
        val integrity = SalesCentral.bootstrapFailureMessage(
            SalesError.Network("play_integrity: TOO_MANY_REQUESTS (-8): quota", integrityErrorCode = -8),
        )
        assertTrue(integrity, integrity.contains("Play Integrity could not sign the request (error -8)"))
        assertFalse(integrity, integrity.contains("offline"))
        val http = SalesCentral.bootstrapFailureMessage(SalesError.Http(401, "invalid_assertion", null))
        assertTrue(http, http.contains("server answered HTTP 401 invalid_assertion"))
        assertFalse(http, http.contains("offline"))
        assertTrue(SalesCentral.bootstrapFailureMessage(null).contains("no user"))
    }

    @Test
    fun `the store keeps why the last bootstrap failed, and forgets it on success`() = runTest {
        val transport = FakeTransport()
        val store = SalesStore(TestFixtures.client(transport))
        transport.enqueue(401, """{ "ok": false, "error": "invalid_assertion" }""")

        store.ensureBootstrapped(UserContext())
        assertEquals("invalid_assertion", (store.lastBootstrapError as SalesError.Http).code)

        transport.enqueue(200, TestFixtures.bundleJson())
        transport.enqueue(200, """{ "subscription": null, "premium": { "tier": "free" } }""")
        store.ensureBootstrapped(UserContext())
        assertNull(store.lastBootstrapError)
    }
}
