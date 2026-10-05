package com.salescentral.sdk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections

/**
 * Play Integrity at scale (1.5.0, droid T3): the server trusts a verified
 * device for a while (`central_sales_rest/utils/integrityTrust.js`), so an
 * asserted call goes out "trust first" — no challenge, no token — and only a
 * `401 attestation_required` costs one token and one retry. When Play cannot
 * issue a token at all, the call says so (`unavailable:<code>`) and the server
 * applies its outage policy instead of the call failing on the device. All of
 * it only once the server has advertised the protocol in a challenge
 * (`playIntegrity.trustSeconds`); against an older server the SDK behaves
 * exactly like 1.4.3.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IntegrityTrustTest {

    private companion object {
        const val CREATE = "aaaaaaaaaaaa"
        const val RESTORE = "bbbbbbbbbbbb"
        const val SPEND = "eeeeeeeeeeee"
        const val CHALLENGE = "222222222222"
        const val ATTEST_KEY = "333333333333"
        const val SPENT = """{ "balance": 5, "locked": 0 }"""
        const val ASSERTION_REQUIRED = """{ "ok": false, "error": "attestation_required", "assertionRequired": true }"""
        const val INTEGRITY_UNAVAILABLE = """{ "ok": false, "error": "integrity_unavailable" }"""
        val RESTORED = TestFixtures.bundleJson().dropLast(1) + """, "restored": false, "applied": [] }"""
    }

    /** Mints "tokens" (counted) or fails as scripted. */
    private class Attest : DeviceAttestService {
        override val isSupported = true
        override val platform = "play_integrity"
        val tokens = Collections.synchronizedList(mutableListOf<String>())
        var registrationError: Exception? = null
        var assertionError: Exception? = null

        override suspend fun generateKey(): String = "new-key"
        override suspend fun attestKey(keyId: String, clientDataHash: ByteArray): ByteArray {
            registrationError?.let { throw it }
            tokens += "register:$keyId"
            return "attestation".toByteArray()
        }
        override suspend fun generateAssertion(keyId: String, clientDataHash: ByteArray): ByteArray {
            assertionError?.let { throw it }
            tokens += "assert:$keyId"
            return "assertion".toByteArray()
        }
    }

    /**
     * The server side of the protocol: a call with a real assertion makes the
     * device trusted; `trust` is admitted once it is; `unavailable:<code>` is
     * answered by [claim].
     */
    private class Server : HttpTransport {
        val seen = Collections.synchronizedList(mutableListOf<FakeTransport.Recorded>())
        /** `playIntegrity.trustSeconds` in challenge responses; null = a server before 1.5. */
        var advertise: Int? = 86_400
        var trusted = false
        var register: Pair<Int, String> = 200 to """{ "ok": true }"""
        var claim: (FakeTransport.Recorded) -> Pair<Int, String> = { 200 to answer(it) }
        var trustFails: IOException? = null

        fun calls(token: String) = seen.filter { it.url.endsWith("/$token") }
        fun assertion(rec: FakeTransport.Recorded) = rec.headers["x-attest-assertion"]

        override suspend fun execute(url: String, method: String, headers: Map<String, String>, body: ByteArray?): HttpTransport.Response {
            val rec = FakeTransport.Recorded(url, method, headers, body?.decodeToString())
            seen += rec
            val (status, json) = when (url.substringAfterLast('/')) {
                CHALLENGE -> 200 to (advertise?.let { """{ "ok": true, "challenge": "Y2hhbGxlbmdl", "playIntegrity": { "trustSeconds": $it } }""" }
                    ?: """{ "ok": true, "challenge": "Y2hhbGxlbmdl" }""")
                ATTEST_KEY -> register
                else -> when (val a = headers["x-attest-assertion"]) {
                    "trust" -> {
                        trustFails?.let { throw it }
                        if (trusted) 200 to answer(rec) else 401 to ASSERTION_REQUIRED
                    }
                    null -> 200 to answer(rec)
                    else -> if (a.startsWith("unavailable:")) claim(rec) else {
                        trusted = true
                        200 to answer(rec)
                    }
                }
            }
            return HttpTransport.Response(status, json.toByteArray())
        }

        companion object {
            fun answer(rec: FakeTransport.Recorded): String = when (rec.url.substringAfterLast('/')) {
                SPEND -> SPENT
                RESTORE -> RESTORED
                else -> TestFixtures.bundleJson()
            }
        }
    }

    private class Rig(test: TestScope, val store: InMemoryTokenStore) {
        val attest = Attest()
        val server = Server()
        val scope = CoroutineScope(StandardTestDispatcher(test.testScheduler) + SupervisorJob())
        val client = newClient()

        fun newClient() = SalesClient(TestFixtures.config(store), server, attestService = attest).also { it.requestScope = scope }
    }

    private fun rigTest(
        storedKey: String? = "stored-key",
        userToken: String? = "user-jwt",
        advertised: Int? = null,
        block: suspend TestScope.(Rig) -> Unit,
    ) = runTest {
        val store = InMemoryTokenStore(initial = userToken).apply {
            storedKey?.let { writeAttestKeyId(it) }
            advertised?.let { writeServerIntegrityTrust(it) }
        }
        val rig = Rig(this, store)
        try {
            block(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    // ------------------------------------------------------------------
    // Trust first
    // ------------------------------------------------------------------

    @Test
    fun `a server that never advertised the protocol gets a token on every call, as in 1_4_3`() = rigTest { rig ->
        rig.server.advertise = null
        rig.client.spendCredits(1, "a")
        rig.client.spendCredits(1, "b")

        assertEquals(2, rig.attest.tokens.size)
        assertEquals(2, rig.server.calls(CHALLENGE).size)
        assertTrue(rig.server.calls(SPEND).none { rig.server.assertion(it) == "trust" })
        assertNull("nothing cached", rig.store.readServerIntegrityTrust())
    }

    @Test
    fun `the advertisement in a challenge turns on trust-first calls`() = rigTest { rig ->
        rig.client.spendCredits(1, "a") // no advertisement cached yet: a token (and the challenge carries it)
        assertEquals(86_400, rig.store.readServerIntegrityTrust())

        rig.client.spendCredits(1, "b")
        rig.client.ensureUser(UserContext())

        assertEquals("one token, for the first call only", 1, rig.attest.tokens.size)
        assertEquals("one challenge", 1, rig.server.calls(CHALLENGE).size)
        val trustFirst = rig.server.calls(SPEND).last()
        assertEquals("trust", rig.server.assertion(trustFirst))
        assertEquals("stored-key", trustFirst.headers["x-attest-key-id"])
        assertFalse("no challenge on a trust-first call", trustFirst.headers.containsKey("x-attest-challenge"))
        assertEquals("user-jwt", trustFirst.headers["x-user-token"])
        assertEquals("trust", rig.server.assertion(rig.server.calls(CREATE).single()))
    }

    @Test
    fun `stale trust costs one token and one retry`() = rigTest(advertised = 86_400) { rig ->
        rig.client.spendCredits(1, "a")

        val spends = rig.server.calls(SPEND)
        assertEquals(listOf("trust", "assertion"), spends.map { rig.server.assertion(it)?.let { a -> if (a == "trust") a else "assertion" } })
        assertEquals("the retry is the same request", spends[0].body, spends[1].body)
        assertEquals(1, rig.attest.tokens.size)
        assertEquals(1, rig.server.calls(CHALLENGE).size)
    }

    @Test
    fun `calls queued behind a stale trust share the one token it costs`() = rigTest(advertised = 86_400) { rig ->
        listOf(
            async { rig.client.spendCredits(1, "a") },
            async { rig.client.spendCredits(1, "b") },
            async { rig.client.ensureUser(UserContext()) },
        ).awaitAll()

        assertEquals("one token for all three", 1, rig.attest.tokens.size)
    }

    @Test
    fun `trustSeconds 0 keeps a token on every call`() = rigTest(advertised = 0) { rig ->
        rig.server.advertise = 0
        rig.client.spendCredits(1, "a")
        rig.client.spendCredits(1, "b")

        assertEquals(2, rig.attest.tokens.size)
        assertTrue(rig.server.calls(SPEND).none { rig.server.assertion(it) == "trust" })
    }

    @Test
    fun `the advertisement survives a relaunch`() = rigTest { rig ->
        rig.client.spendCredits(1, "a")
        val relaunched = rig.newClient()

        relaunched.spendCredits(1, "b")

        assertEquals("trust", rig.server.assertion(rig.server.calls(SPEND).last()))
        assertEquals(1, rig.server.calls(CHALLENGE).size)
    }

    @Test
    fun `a server that stops advertising is followed`() = rigTest(advertised = 86_400) { rig ->
        rig.server.advertise = null // e.g. a rolled-back server: trust → 401 attestation_required
        rig.client.spendCredits(1, "a")
        assertNull("the challenge said nothing: forgotten", rig.store.readServerIntegrityTrust())

        rig.client.spendCredits(1, "b")
        assertEquals("back to one token per call, no trust attempts", "assertion", rig.server.calls(SPEND).last().let { if (rig.server.assertion(it) == "trust") "trust" else "assertion" })
        assertEquals(1, rig.server.calls(SPEND).count { rig.server.assertion(it) == "trust" })
    }

    @Test
    fun `a tokenless bootstrap and a restore never go trust first`() = rigTest(userToken = null, advertised = 86_400) { rig ->
        rig.server.trusted = true
        rig.client.ensureUser(UserContext())
        rig.client.restorePurchases(receipts = listOf("{}"))

        assertTrue(rig.server.calls(CREATE).none { rig.server.assertion(it) == "trust" })
        assertTrue(rig.server.calls(RESTORE).none { rig.server.assertion(it) == "trust" })
        assertEquals(2, rig.attest.tokens.size)
    }

    @Test
    fun `a transport failure on a trust-first call is not retried with a token`() = rigTest(advertised = 86_400) { rig ->
        rig.server.trustFails = IOException("offline")

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == null)
        assertEquals(0, rig.attest.tokens.size)
    }

    // ------------------------------------------------------------------
    // Play cannot issue a token: the server's outage policy decides
    // ------------------------------------------------------------------

    private val quota = SalesError.Network("play_integrity: TOO_MANY_REQUESTS (-8): quota", integrityErrorCode = -8)

    @Test
    fun `a device that cannot get a token says so, with its key`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.assertionError = quota

        val credits = rig.client.spendCredits(1, "a")

        assertEquals(5, credits.balance)
        val claim = rig.server.calls(SPEND).last()
        assertEquals("unavailable:-8", rig.server.assertion(claim))
        assertEquals("stored-key", claim.headers["x-attest-key-id"])
        assertFalse(claim.headers.containsKey("x-attest-challenge"))
        assertEquals("stored-key", rig.store.readAttestKeyId())
    }

    @Test
    fun `a claim the server refuses surfaces the device's own error, as in 1_4_3`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.assertionError = quota
        rig.server.claim = { 503 to INTEGRITY_UNAVAILABLE }

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == -8)
        assertEquals("user-jwt", rig.store.read())
        assertEquals("stored-key", rig.store.readAttestKeyId())
    }

    @Test
    fun `a claim admitted past the gate surfaces the server's answer`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.assertionError = quota
        rig.server.claim = { 402 to """{ "ok": false, "error": "insufficient_credits" }""" }

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertEquals("insufficient_credits", (thrown as SalesError.Http).code)
    }

    @Test
    fun `no claim to a server that never advertised the protocol`() = rigTest { rig ->
        rig.server.advertise = null
        rig.attest.assertionError = quota

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == -8)
        assertTrue("nothing sent", rig.server.calls(SPEND).isEmpty())
    }

    @Test
    fun `a first launch Play cannot sign bootstraps without a key`() = rigTest(storedKey = null, userToken = null) { rig ->
        rig.attest.registrationError = quota

        val user = rig.client.ensureUser(UserContext())

        assertEquals("u1", user.id)
        val bootstrap = rig.server.calls(CREATE).single()
        assertEquals("unavailable:-8", rig.server.assertion(bootstrap))
        assertFalse("no key to name", bootstrap.headers.containsKey("x-attest-key-id"))
        assertTrue("nothing registered", rig.server.calls(ATTEST_KEY).isEmpty())
        assertNull(rig.store.readAttestKeyId())
        assertEquals("jwt-1", rig.store.read())
    }

    @Test
    fun `a registration the server cannot verify bootstraps without a key, code 0`() = rigTest(storedKey = null, userToken = null) { rig ->
        rig.server.register = 503 to INTEGRITY_UNAVAILABLE

        rig.client.ensureUser(UserContext())

        assertEquals("unavailable:0", rig.server.assertion(rig.server.calls(CREATE).single()))
        assertNull(rig.store.readAttestKeyId())
    }

    @Test
    fun `a failed verdict is not an outage`() = rigTest(storedKey = null, userToken = null) { rig ->
        rig.server.register = 401 to """{ "ok": false, "error": "invalid_attestation" }"""

        val thrown = runCatching { rig.client.ensureUser(UserContext()) }.exceptionOrNull()

        assertEquals("invalid_attestation", (thrown as SalesError.Http).code)
        assertTrue("no claim", rig.server.calls(CREATE).isEmpty())
    }

    @Test
    fun `an unreachable server is not an outage either`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.assertionError = SalesError.Network("Unable to resolve host")

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == null)
        assertTrue(rig.server.calls(SPEND).none { rig.server.assertion(it)?.startsWith("unavailable:") == true })
    }
}
