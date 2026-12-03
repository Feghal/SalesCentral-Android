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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.Collections

/**
 * Play Integrity at scale (1.6.x, droid T3 + fix rounds 1 and 2). The server
 * trusts a verified device for a while (`central_sales_rest/utils/integrityTrust.js`),
 * but only for calls SIGNED by that phone's device key: an Android Keystore
 * EC P-256 key registered with a verdict (its SPKI bound into the
 * registration nonce). A trust-first call fetches a challenge, signs
 * clientDataHash = SHA256(challenge ‖ SHA256(body)) locally and goes out as
 * `x-attest-assertion: trust:<signature>` — no Play Integrity token; only
 * `401 attestation_required` costs one token and one retry. Since 1.6.1 the
 * token calls of a device with a device key are signed too
 * (`<token>.<signature>`), and a token the server could not verify is answered
 * on that call (no second, claim call). When Play cannot issue a token for one
 * of Google's retryable reasons, the call goes out as a claim
 * (`unavailable:<code>[:<signature>]`) and the server's outage policy decides;
 * any other integrity error surfaces as it is. The Keystore: a key it cannot
 * read or use right now is kept (the call fails, retryable), a lost one is
 * replaced and its alias deleted, and a Keystore that cannot make keys is
 * retried weekly, not at every launch. All of it only once the server has
 * advertised the protocol (`playIntegrity.version` ≥ 2); against an older
 * server the SDK behaves exactly like 1.4.3.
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
        // What the server answers a claim whose code is not an outage.
        const val ATTESTATION_REQUIRED = """{ "ok": false, "error": "attestation_required" }"""
        val RESTORED = TestFixtures.bundleJson().dropLast(1) + """, "restored": false, "applied": [] }"""

        fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
        fun challengeFor(n: Int): String = Base64.getUrlEncoder().withoutPadding().encodeToString("challenge-$n".toByteArray())
        fun b64urlDecode(s: String): ByteArray = Base64.getUrlDecoder().decode(s)
        fun clientDataHash(challenge: String, body: String?): ByteArray =
            sha256(b64urlDecode(challenge) + sha256((body ?: "").toByteArray()))
    }

    /**
     * Mints "tokens" (counted) or fails as scripted, and holds software
     * device keys standing in for the Android Keystore.
     */
    private class Attest : DeviceAttestService {
        override val isSupported = true
        override val platform = "play_integrity"
        val tokens = Collections.synchronizedList(mutableListOf<String>())
        val tokenNonceInputs = Collections.synchronizedList(mutableListOf<ByteArray>())
        val keys = mutableMapOf<String, KeyPair>()
        val created = Collections.synchronizedList(mutableListOf<String>())
        val deleted = Collections.synchronizedList(mutableListOf<String>())
        var registrationError: Exception? = null
        var assertionError: Exception? = null
        var deviceKeysWork = true
        /** The Keystore cannot be read / cannot sign right now (a transient failure, not a lost key). */
        var readFails: Exception? = null
        var signFails: Exception? = null
        /** …or only for these keys: a key stuck unreadable / unusable (e.g. after an OS update), its replacement fine. */
        val readFailsFor = Collections.synchronizedSet(mutableSetOf<String>())
        val signFailsFor = Collections.synchronizedSet(mutableSetOf<String>())
        var nextKey = 0

        override suspend fun generateKey(): String = "new-key-${++nextKey}"
        override suspend fun attestKey(keyId: String, clientDataHash: ByteArray): ByteArray {
            registrationError?.let { throw it }
            tokens += "register:$keyId"
            tokenNonceInputs += clientDataHash
            return "attestation".toByteArray()
        }
        override suspend fun generateAssertion(keyId: String, clientDataHash: ByteArray): ByteArray {
            assertionError?.let { throw it }
            tokens += "assert:$keyId"
            return "assertion".toByteArray()
        }

        override val supportsDeviceKey: Boolean get() = true
        override suspend fun createDeviceKey(keyId: String): ByteArray? {
            created += keyId
            if (!deviceKeysWork) return null
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            keys[keyId] = pair
            return pair.public.encoded
        }
        override suspend fun deviceKeyPublic(keyId: String): ByteArray? {
            readFails?.let { throw it }
            if (keyId in readFailsFor) throw java.security.KeyStoreException("invalid key blob")
            return keys[keyId]?.public?.encoded
        }
        override suspend fun signWithDeviceKey(keyId: String, data: ByteArray): ByteArray {
            signFails?.let { throw it }
            if (keyId in signFailsFor) throw java.security.ProviderException("Keystore operation failed")
            val pair = keys[keyId] ?: throw AttestKeyInvalidatedException("device key gone")
            return Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(data); sign() }
        }
        override suspend fun deleteDeviceKey(keyId: String) {
            deleted += keyId
            keys.remove(keyId)
        }
    }

    /**
     * The server side of the protocol. Registrations store the device key
     * (and check it is bound into the token's nonce); `trust:<sig>` is admitted
     * once the device is trusted AND the signature verifies over
     * clientDataHash with that key; `unavailable:<code>[:<sig>]` is answered by
     * [claim]; a real assertion makes the device trusted. A token call on a key
     * with a device key must carry that key's signature (`<token>.<sig>`, 1.6.1):
     * without it the key is unknown to the caller (`401 unknown_attest_key`).
     */
    private class Server(private val attest: Attest) : HttpTransport {
        val seen = Collections.synchronizedList(mutableListOf<FakeTransport.Recorded>())
        /** `playIntegrity.trustSeconds` in challenge responses; null = a server before the protocol. */
        var advertise: Int? = 86_400
        var version: Int? = 2
        var trusted = false
        var register: Pair<Int, String>? = null
        var tokenCall: ((FakeTransport.Recorded) -> Pair<Int, String>?) = { null }
        var claim: (FakeTransport.Recorded) -> Pair<Int, String> = { 200 to answer(it) }
        var trustFails: IOException? = null
        val registeredKeys = mutableMapOf<String, ByteArray?>()
        val badSignatures = Collections.synchronizedList(mutableListOf<String>())
        private var challenges = 0

        fun calls(token: String) = seen.filter { it.url.endsWith("/$token") }
        fun assertion(rec: FakeTransport.Recorded) = rec.headers["x-attest-assertion"]
        fun kind(rec: FakeTransport.Recorded): String = when (val a = assertion(rec)) {
            null -> "none"
            else -> when {
                a.startsWith("trust") -> "trust"
                a.startsWith("unavailable:") -> "claim"
                a.contains('.') -> "signed-token"
                else -> "token"
            }
        }
        fun isToken(rec: FakeTransport.Recorded) = kind(rec).endsWith("token")

        private fun signedBy(rec: FakeTransport.Recorded, sigB64: String): Boolean {
            val spki = registeredKeys[rec.headers["x-attest-key-id"]] ?: return false
            val challenge = rec.headers["x-attest-challenge"] ?: return false
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
            return Signature.getInstance("SHA256withECDSA").run {
                initVerify(key); update(clientDataHash(challenge, rec.body)); verify(Base64.getDecoder().decode(sigB64))
            }
        }

        override suspend fun execute(url: String, method: String, headers: Map<String, String>, body: ByteArray?): HttpTransport.Response {
            val rec = FakeTransport.Recorded(url, method, headers, body?.decodeToString())
            seen += rec
            val (status, json) = when (url.substringAfterLast('/')) {
                CHALLENGE -> {
                    val adv = advertise?.let { s -> ", \"playIntegrity\": { \"trustSeconds\": $s" + (version?.let { ", \"version\": $it" } ?: "") + " }" } ?: ""
                    200 to """{ "ok": true, "challenge": "${challengeFor(++challenges)}"$adv }"""
                }
                ATTEST_KEY -> register ?: run {
                    val reg = JSONObject(rec.body!!)
                    val spki = reg.optString("publicKey", "").takeIf { it.isNotEmpty() }?.let { Base64.getDecoder().decode(it) }
                    val ch = b64urlDecode(reg.getString("challenge"))
                    val expected = sha256(if (spki != null) ch + sha256(spki) else ch)
                    if (!attest.tokenNonceInputs.last().contentEquals(expected)) 401 to """{ "ok": false, "error": "invalid_attestation" }"""
                    else {
                        registeredKeys[reg.getString("keyId")] = spki
                        200 to """{ "ok": true }"""
                    }
                }
                else -> {
                    val a = headers["x-attest-assertion"]
                    val keyId = headers["x-attest-key-id"]
                    when {
                        a == null -> 200 to answer(rec)
                        keyId != null && !registeredKeys.containsKey(keyId) -> 401 to """{ "ok": false, "error": "unknown_attest_key" }"""
                        a.startsWith("trust:") -> {
                            trustFails?.let { throw it }
                            if (!signedBy(rec, a.removePrefix("trust:"))) {
                                badSignatures += a
                                401 to ASSERTION_REQUIRED
                            } else if (trusted) 200 to answer(rec) else 401 to ASSERTION_REQUIRED
                        }
                        a.startsWith("unavailable:") -> {
                            val parts = a.split(':')
                            if (parts.size == 3 && !signedBy(rec, parts[2])) badSignatures += a
                            claim(rec)
                        }
                        else -> {
                            val signature = a.substringAfter('.', "").takeIf { a.contains('.') }
                            // Only a server that speaks the protocol knows about signed tokens.
                            val speaksProtocol = advertise != null && (version ?: 1) >= 2
                            val keyed = speaksProtocol && registeredKeys[keyId] != null
                            when {
                                keyed && signature == null -> 401 to """{ "ok": false, "error": "unknown_attest_key" }"""
                                signature != null && !signedBy(rec, signature) -> {
                                    badSignatures += a
                                    401 to """{ "ok": false, "error": "invalid_assertion" }"""
                                }
                                else -> tokenCall(rec) ?: run {
                                    trusted = true
                                    200 to answer(rec)
                                }
                            }
                        }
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

    /** Test clock: `now` is whatever the test last set it to. */
    private class MutableClock(@Volatile var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
    }

    private class Rig(test: TestScope, val store: InMemoryTokenStore) {
        val attest = Attest()
        val server = Server(attest)
        val clock = MutableClock(Instant.parse("2026-10-07T12:00:00Z"))
        /** This device's own SDK state (the no-backup directory on a phone): it outlives a process, not a restore. */
        val device = InMemoryDeviceLocalStore()
        val scope = CoroutineScope(StandardTestDispatcher(test.testScheduler) + SupervisorJob())
        val client = newClient()

        /**
         * A new process (a cold start): same stores, fresh in-memory state. With
         * a fresh [deviceLocal], the app's data restored onto ANOTHER phone: the
         * token store comes back with Auto Backup, the device state does not.
         */
        fun newClient(deviceLocal: DeviceLocalStore = device) =
            SalesClient(TestFixtures.config(store), server, attestService = attest, clock = clock).also {
                it.requestScope = scope
                it.deviceLocal = deviceLocal
            }
    }

    /**
     * [deviceKey]: the stored key holds a device key (registered with 1.6.0);
     * false = a key from SDK ≤1.5 (UUID only).
     */
    private fun rigTest(
        storedKey: String? = "stored-key",
        deviceKey: Boolean = true,
        userToken: String? = "user-jwt",
        advertised: Int? = null,
        block: suspend TestScope.(Rig) -> Unit,
    ) = runTest {
        val store = InMemoryTokenStore(initial = userToken).apply {
            storedKey?.let { writeAttestKeyId(it) }
            advertised?.let { writeServerIntegrityTrust(it) }
        }
        val rig = Rig(this, store)
        storedKey?.let { k ->
            rig.server.registeredKeys[k] = if (deviceKey) rig.attest.createDeviceKey(k) else null
        }
        try {
            block(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private val quota = SalesError.Network("play_integrity: TOO_MANY_REQUESTS (-8): quota", integrityErrorCode = -8)

    // ------------------------------------------------------------------
    // The protocol only against a server that advertises it
    // ------------------------------------------------------------------

    @Test
    fun `a server that never advertised the protocol gets a token on every call, as in 1_4_3`() = rigTest { rig ->
        rig.server.advertise = null
        rig.client.spendCredits(1, "a")
        rig.client.spendCredits(1, "b")

        assertEquals(2, rig.attest.tokens.size)
        assertEquals(2, rig.server.calls(CHALLENGE).size)
        assertTrue(rig.server.calls(SPEND).all { rig.server.kind(it) == "token" })
        assertNull("nothing cached", rig.store.readServerIntegrityTrust())
    }

    @Test
    fun `a 1_5_0-era advertisement (no version) is not the protocol`() = rigTest { rig ->
        rig.server.version = null
        rig.client.spendCredits(1, "a")
        rig.client.spendCredits(1, "b")

        assertTrue(rig.server.calls(SPEND).all { rig.server.kind(it) == "token" })
        assertNull(rig.store.readServerIntegrityTrust())
    }

    @Test
    fun `registration binds a device key into the verdict, only for a server that advertises the protocol`() =
        rigTest(storedKey = null, userToken = null) { rig ->
            rig.client.ensureUser(UserContext())

            val reg = JSONObject(rig.server.calls(ATTEST_KEY).single().body!!)
            val spki = Base64.getDecoder().decode(reg.getString("publicKey"))
            assertTrue("the SPKI the device holds", spki.contentEquals(rig.attest.deviceKeyPublic(reg.getString("keyId"))))
            assertNotNull("the server verified the nonce binding", rig.server.registeredKeys[reg.getString("keyId")])
        }

    @Test
    fun `against an older server registration carries no device key (its nonce would not match)`() =
        rigTest(storedKey = null, userToken = null) { rig ->
            rig.server.advertise = null
            rig.client.ensureUser(UserContext())

            val reg = JSONObject(rig.server.calls(ATTEST_KEY).single().body!!)
            assertFalse(reg.has("publicKey"))
            assertTrue("no device key made", rig.attest.keys.isEmpty())
        }

    // ------------------------------------------------------------------
    // Trust first, signed
    // ------------------------------------------------------------------

    @Test
    fun `trust-first calls are signed by the device key, with no token`() = rigTest { rig ->
        rig.client.spendCredits(1, "a") // nothing cached yet: a token, and the challenge carries the advertisement
        assertEquals(86_400, rig.store.readServerIntegrityTrust())

        rig.client.spendCredits(1, "b")
        rig.client.ensureUser(UserContext())

        assertEquals("one token, for the first call only", 1, rig.attest.tokens.size)
        val trustFirst = rig.server.calls(SPEND).last()
        assertEquals("trust", rig.server.kind(trustFirst))
        assertEquals("stored-key", trustFirst.headers["x-attest-key-id"])
        assertNotNull("a fresh challenge per signed call", trustFirst.headers["x-attest-challenge"])
        assertEquals("user-jwt", trustFirst.headers["x-user-token"])
        assertEquals("trust", rig.server.kind(rig.server.calls(CREATE).single()))
        assertTrue("every signature verified on the server", rig.server.badSignatures.isEmpty())
    }

    @Test
    fun `stale trust costs one token and one retry`() = rigTest(advertised = 86_400) { rig ->
        rig.client.spendCredits(1, "a")

        val spends = rig.server.calls(SPEND)
        assertEquals(listOf("trust", "signed-token"), spends.map { rig.server.kind(it) })
        assertEquals("the retry is the same request", spends[0].body, spends[1].body)
        assertEquals(1, rig.attest.tokens.size)
    }

    // ------------------------------------------------------------------
    // 1.6.1: token calls are signed too (fix round 2, R4)
    // ------------------------------------------------------------------

    @Test
    fun `a device with a device key signs its token calls`() = rigTest(advertised = 0) { rig ->
        rig.server.advertise = 0 // trust off: every call carries a token
        rig.client.spendCredits(1, "a")
        rig.client.ensureUser(UserContext())

        val tokenCalls = rig.server.seen.filter { rig.server.isToken(it) }
        assertEquals(2, tokenCalls.size)
        assertTrue("both signed: ${tokenCalls.map { rig.server.kind(it) }}", tokenCalls.all { rig.server.kind(it) == "signed-token" })
        assertTrue("and the server verified each signature", rig.server.badSignatures.isEmpty())
        assertEquals("one token each, nothing re-registered", 2, rig.attest.tokens.size)
    }

    @Test
    fun `a key without a device key sends its tokens as before`() = rigTest(deviceKey = false, advertised = 0) { rig ->
        rig.server.advertise = 0
        rig.client.spendCredits(1, "a")

        assertEquals("token", rig.server.kind(rig.server.calls(SPEND).single()))
        assertTrue("no key to replace while the server trusts nothing", rig.server.calls(ATTEST_KEY).isEmpty())
    }

    @Test
    fun `no signature for a server that does not speak the protocol`() = rigTest { rig ->
        rig.server.advertise = null
        rig.client.spendCredits(1, "a")

        assertEquals("an older server reads the assertion as one base64 token", "token", rig.server.kind(rig.server.calls(SPEND).single()))
    }

    @Test
    fun `a lost device key the SDK could not tell from a legacy key is replaced when the server says the key is unknown`() =
        rigTest(advertised = 0) { rig ->
            rig.server.advertise = 0 // trust off: nothing replaces the key up front
            rig.attest.keys.clear() // the Keystore lost it; the prefs kept the key id

            val credits = rig.client.spendCredits(1, "a")

            assertEquals(5, credits.balance)
            val spends = rig.server.calls(SPEND)
            assertEquals("unsigned (it looked like a legacy key), then signed with a new key", listOf("token", "signed-token"), spends.map { rig.server.kind(it) })
            val newKey = rig.store.readAttestKeyId()!!
            assertTrue(newKey != "stored-key")
            assertNotNull("registered with a device key", rig.server.registeredKeys[newKey])
            assertTrue("the old key's alias is cleaned up", rig.attest.deleted.contains("stored-key"))
        }

    @Test
    fun `a token the server could not verify is answered on the call itself — no second, claim call`() = rigTest(advertised = 86_400) { rig ->
        rig.server.tokenCall = { 503 to INTEGRITY_UNAVAILABLE }

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertEquals("integrity_unavailable", (thrown as SalesError.Http).code)
        assertEquals(503, thrown.status)
        assertEquals("the server weighed the device signature on the token call (its outage grace)", listOf("trust", "signed-token"), rig.server.calls(SPEND).map { rig.server.kind(it) })
    }

    // ------------------------------------------------------------------
    // 1.6.1: the Keystore (fix round 2, R7)
    // ------------------------------------------------------------------

    @Test
    fun `a broken Keystore is not retried at every cold start`() = rigTest(deviceKey = false, advertised = 86_400) { rig ->
        rig.attest.deviceKeysWork = false
        rig.client.spendCredits(1, "a")
        assertEquals("tried once", 1, rig.server.calls(ATTEST_KEY).size)

        rig.newClient().spendCredits(1, "b") // a cold start, a day later
        rig.clock.now = rig.clock.now.plus(Duration.ofDays(1))
        rig.newClient().spendCredits(1, "c")
        assertEquals("not again at the next launches", 1, rig.server.calls(ATTEST_KEY).size)
        assertTrue("a token per call meanwhile", rig.server.calls(SPEND).all { rig.server.kind(it) == "token" })

        rig.clock.now = rig.clock.now.plus(Duration.ofDays(7))
        rig.newClient().spendCredits(1, "d")
        assertEquals("tried again after a week", 2, rig.server.calls(ATTEST_KEY).size)
    }

    @Test
    fun `a device key the Keystore cannot read right now is neither replaced nor bypassed`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.readFails = java.security.KeyStoreException("keystore busy")

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == null)
        assertTrue("nothing sent", rig.server.calls(SPEND).isEmpty())
        assertTrue("no new key", rig.server.calls(ATTEST_KEY).isEmpty())
        assertEquals("no token spent", 0, rig.attest.tokens.size)
        assertEquals("stored-key", rig.store.readAttestKeyId())
        assertTrue("nothing deleted", rig.attest.deleted.isEmpty())

        rig.attest.readFails = null
        rig.client.spendCredits(1, "b")
        assertEquals("then works with the same key", "stored-key", rig.server.calls(SPEND).last().headers["x-attest-key-id"])
    }

    @Test
    fun `a signature the Keystore cannot make right now keeps the key`() = rigTest(advertised = 86_400) { rig ->
        rig.server.trusted = true
        rig.attest.signFails = java.security.ProviderException("keystore busy")

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == null)
        assertEquals("stored-key", rig.store.readAttestKeyId())
        assertTrue(rig.server.calls(ATTEST_KEY).isEmpty())
        assertEquals(0, rig.attest.tokens.size)
    }

    @Test
    fun `replaced device keys are deleted from the Keystore`() = rigTest(advertised = 86_400) { rig ->
        // The stored key's alias is gone and its replacement's registration
        // fails after its device key was made: both aliases are deleted.
        rig.attest.keys.remove("stored-key")
        rig.server.register = 401 to """{ "ok": false, "error": "invalid_attestation" }"""
        runCatching { rig.client.spendCredits(1, "a") }
        val failed = rig.attest.created.last()
        assertTrue("the failed registration's key: ${rig.attest.deleted}", rig.attest.deleted.contains(failed))
        assertTrue("and the lost key's alias", rig.attest.deleted.contains("stored-key"))
        assertNull(rig.store.readAttestKeyId())

        // A key the server no longer knows is dropped, alias and all.
        rig.server.register = null
        rig.client.spendCredits(1, "b")
        val current = rig.store.readAttestKeyId()!!
        rig.server.registeredKeys.remove(current)
        val before = rig.attest.deleted.size
        rig.client.spendCredits(1, "c")
        assertTrue("the unknown key's alias", rig.attest.deleted.drop(before).contains(current))
        val replacement = rig.store.readAttestKeyId()!!
        assertTrue(replacement != current)
        assertNotNull("a new key, with a device key", rig.attest.deviceKeyPublic(replacement))
    }

    // ------------------------------------------------------------------
    // 1.6.2: a key that stays unusable, and the device state off backups (fix round 3, N1/N5)
    // ------------------------------------------------------------------

    @Test
    fun `a device key the Keystore keeps failing to read is replaced after 3 failures spanning an hour`() =
        rigTest(advertised = 86_400) { rig ->
            rig.attest.readFailsFor += "stored-key" // e.g. "invalid key blob" after an OS update: the alias is there, the key is not usable
            repeat(2) { i ->
                val thrown = runCatching { rig.client.spendCredits(1, "f$i") }.exceptionOrNull()
                assertTrue("failure $i stays retryable: $thrown", thrown is SalesError.Network && thrown.integrityErrorCode == null)
                rig.clock.now = rig.clock.now.plus(Duration.ofMinutes(20))
            }
            assertTrue("kept so far", rig.server.calls(ATTEST_KEY).isEmpty())

            rig.clock.now = rig.clock.now.plus(Duration.ofMinutes(30)) // 70 min after the first failure
            val credits = rig.newClient().spendCredits(1, "after") // the count survives a cold start

            assertEquals(5, credits.balance)
            assertEquals("one new key — one verdict", 1, rig.server.calls(ATTEST_KEY).size)
            val replacement = rig.store.readAttestKeyId()!!
            assertTrue(replacement != "stored-key")
            assertNotNull("with a device key", rig.attest.deviceKeyPublic(replacement))
            assertTrue("the stuck key's alias is deleted", rig.attest.deleted.contains("stored-key"))
            assertTrue(rig.server.badSignatures.isEmpty())
        }

    @Test
    fun `failures within an hour keep the key`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.readFailsFor += "stored-key"
        repeat(5) { i ->
            val thrown = runCatching { rig.client.spendCredits(1, "f$i") }.exceptionOrNull()
            assertTrue("$thrown", thrown is SalesError.Network)
            rig.clock.now = rig.clock.now.plus(Duration.ofMinutes(10))
        }

        assertTrue("5 failures in 50 minutes: a transient Keystore problem, not a lost key", rig.server.calls(ATTEST_KEY).isEmpty())
        assertEquals("stored-key", rig.store.readAttestKeyId())
        assertTrue(rig.attest.deleted.isEmpty())
    }

    @Test
    fun `a success in between starts the count again`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.readFailsFor += "stored-key"
        repeat(2) { i ->
            runCatching { rig.client.spendCredits(1, "f$i") }
            rig.clock.now = rig.clock.now.plus(Duration.ofMinutes(20))
        }
        rig.attest.readFailsFor -= "stored-key"
        rig.client.spendCredits(1, "works")
        rig.clock.now = rig.clock.now.plus(Duration.ofHours(2))
        rig.attest.readFailsFor += "stored-key"

        val thrown = runCatching { rig.client.spendCredits(1, "again") }.exceptionOrNull()

        assertTrue("one failure since the success: kept — $thrown", thrown is SalesError.Network)
        assertTrue(rig.server.calls(ATTEST_KEY).isEmpty())
        assertEquals("stored-key", rig.store.readAttestKeyId())
    }

    @Test
    fun `a device key the Keystore keeps failing to use is replaced too`() = rigTest(advertised = 86_400) { rig ->
        rig.server.trusted = true
        rig.attest.signFailsFor += "stored-key"
        repeat(2) { i ->
            val thrown = runCatching { rig.client.spendCredits(1, "f$i") }.exceptionOrNull()
            assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == null)
            rig.clock.now = rig.clock.now.plus(Duration.ofMinutes(40))
        }

        assertEquals(5, rig.client.spendCredits(1, "after").balance)

        assertEquals(1, rig.server.calls(ATTEST_KEY).size)
        assertTrue(rig.attest.deleted.contains("stored-key"))
        assertTrue(rig.store.readAttestKeyId() != "stored-key")
    }

    @Test
    fun `the Keystore retry date does not ride a restore onto another phone`() =
        rigTest(deviceKey = false, advertised = 86_400) { rig ->
            rig.attest.deviceKeysWork = false
            rig.client.spendCredits(1, "a") // this phone's Keystore cannot make keys: try again in a week
            rig.newClient().spendCredits(1, "b") // this phone, a cold start: no new attempt
            assertEquals(1, rig.server.calls(ATTEST_KEY).size)

            // The app's data restored onto another phone (Auto Backup): the token
            // store — key id, session — comes back; this device's state does not.
            rig.attest.deviceKeysWork = true
            rig.newClient(deviceLocal = InMemoryDeviceLocalStore()).spendCredits(1, "c")

            assertEquals("the new phone makes its device key at once", 2, rig.server.calls(ATTEST_KEY).size)
            assertNotNull(rig.attest.deviceKeyPublic(rig.store.readAttestKeyId()!!))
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
        assertTrue(rig.server.calls(SPEND).none { rig.server.kind(it) == "trust" })
    }

    @Test
    fun `the advertisement survives a relaunch`() = rigTest { rig ->
        rig.client.spendCredits(1, "a")

        rig.newClient().spendCredits(1, "b")

        assertEquals("trust", rig.server.kind(rig.server.calls(SPEND).last()))
        assertEquals(1, rig.attest.tokens.size)
    }

    @Test
    fun `a server that stops advertising is followed`() = rigTest(advertised = 86_400) { rig ->
        rig.server.advertise = null
        rig.client.spendCredits(1, "a")
        assertNull("the challenge said nothing: forgotten", rig.store.readServerIntegrityTrust())

        rig.client.spendCredits(1, "b")
        assertEquals(1, rig.server.calls(SPEND).count { rig.server.kind(it) == "trust" })
    }

    @Test
    fun `a tokenless bootstrap and a restore never go trust first`() = rigTest(userToken = null, advertised = 86_400) { rig ->
        rig.server.trusted = true
        rig.client.ensureUser(UserContext())
        rig.client.restorePurchases(receipts = listOf("{}"))

        assertTrue(rig.server.calls(CREATE).none { rig.server.kind(it) == "trust" })
        assertTrue(rig.server.calls(RESTORE).none { rig.server.kind(it) == "trust" })
        assertEquals(2, rig.attest.tokens.size)
    }

    @Test
    fun `a transport failure on a trust-first call is not retried with a token`() = rigTest(advertised = 86_400) { rig ->
        rig.server.trustFails = IOException("offline")

        val thrown = runCatching { rig.client.spendCredits(1, "a") }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == null)
        assertEquals(0, rig.attest.tokens.size)
    }

    @Test
    fun `a key from SDK 1_5 or older is replaced once by one with a device key`() =
        rigTest(deviceKey = false, advertised = 86_400) { rig ->
            rig.client.spendCredits(1, "a")
            rig.client.spendCredits(1, "b")

            assertEquals("one new key", 1, rig.server.calls(ATTEST_KEY).size)
            val newKey = JSONObject(rig.server.calls(ATTEST_KEY).single().body!!).getString("keyId")
            assertEquals(newKey, rig.store.readAttestKeyId())
            assertNotNull(rig.attest.deviceKeyPublic(newKey))
            assertEquals("then rides its trust", "trust", rig.server.kind(rig.server.calls(SPEND).last()))
        }

    @Test
    fun `a device that cannot make a device key does not re-register in a loop`() =
        rigTest(deviceKey = false, advertised = 86_400) { rig ->
            rig.attest.deviceKeysWork = false
            repeat(3) { rig.client.spendCredits(1, "x$it") }

            assertEquals("tried once", 1, rig.server.calls(ATTEST_KEY).size)
            assertTrue("then a token per call, as before", rig.server.calls(SPEND).all { rig.server.kind(it) == "token" })
        }

    @Test
    fun `a lost device key is replaced`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.keys.clear() // e.g. the Keystore was wiped; the prefs survived
        rig.client.spendCredits(1, "a")

        assertEquals(1, rig.server.calls(ATTEST_KEY).size)
        assertNotNull(rig.attest.deviceKeyPublic(rig.store.readAttestKeyId()!!))
    }

    // ------------------------------------------------------------------
    // Play cannot issue a token: only Google's retryable reasons are an outage
    // ------------------------------------------------------------------

    @Test
    fun `a device that cannot get a token says so, signed by its device key`() = rigTest(advertised = 86_400) { rig ->
        rig.attest.assertionError = quota

        val credits = rig.client.spendCredits(1, "a")

        assertEquals(5, credits.balance)
        val claim = rig.server.calls(SPEND).last()
        assertTrue(rig.server.assertion(claim)!!.startsWith("unavailable:-8:"))
        assertEquals("stored-key", claim.headers["x-attest-key-id"])
        assertNotNull(claim.headers["x-attest-challenge"])
        assertTrue(rig.server.badSignatures.isEmpty())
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
    fun `codes that are not an outage are still claimed, so the server can log why`() = rigTest(advertised = 86_400) { rig ->
        // The server refuses them (only retryable codes reach its outage
        // policy); the call then surfaces the device's own error, as before.
        rig.server.claim = { 401 to ATTESTATION_REQUIRED }
        val codes = listOf(-1, -2, -9, -14, -15, -16, -18)
        for (code in codes) {
            rig.attest.assertionError = SalesError.Network("play_integrity: ($code)", integrityErrorCode = code)
            val thrown = runCatching { rig.client.spendCredits(1, "c$code") }.exceptionOrNull()
            assertTrue("$code: $thrown", thrown is SalesError.Network && thrown.integrityErrorCode == code)
        }
        val claimed = rig.server.calls(SPEND).filter { rig.server.kind(it) == "claim" }.map { rig.server.assertion(it)!!.split(':')[1].toInt() }
        assertEquals(codes, claimed)
        assertEquals("the session survives", "user-jwt", rig.store.read())
        assertEquals("stored-key", rig.store.readAttestKeyId())
    }

    @Test
    fun `a first launch on a phone without Play reports its code on the bootstrap`() = rigTest(storedKey = null, userToken = null) { rig ->
        rig.attest.registrationError = SalesError.Network("play_integrity: PLAY_STORE_NOT_FOUND (-2)", integrityErrorCode = -2)
        rig.server.claim = { 401 to ATTESTATION_REQUIRED }

        val thrown = runCatching { rig.client.ensureUser(UserContext()) }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network && thrown.integrityErrorCode == -2)
        assertEquals("unavailable:-2", rig.server.assertion(rig.server.calls(CREATE).single()))
        assertNull(rig.store.read())
    }

    @Test
    fun `every retryable code is claimed`() = rigTest(advertised = 86_400) { rig ->
        // Classic IntegrityErrorCode numbers: CLIENT_TRANSIENT_ERROR is -17 there
        // (-18 is the standard API's number for it).
        for (code in listOf(-3, -8, -12, -17, -100, 0)) {
            rig.attest.assertionError = SalesError.Network("play_integrity: ($code)", integrityErrorCode = code)
            rig.client.spendCredits(1, "r$code")
        }
        val claimed = rig.server.calls(SPEND).filter { rig.server.kind(it) == "claim" }.map { rig.server.assertion(it)!!.split(':')[1].toInt() }
        assertEquals(listOf(-3, -8, -12, -17, -100, 0), claimed)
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
    fun `a first launch Play cannot sign bootstraps without a key, unsigned`() = rigTest(storedKey = null, userToken = null) { rig ->
        rig.attest.registrationError = quota

        val user = rig.client.ensureUser(UserContext())

        assertEquals("u1", user.id)
        val bootstrap = rig.server.calls(CREATE).single()
        assertEquals("unavailable:-8", rig.server.assertion(bootstrap))
        assertFalse("no key to name", bootstrap.headers.containsKey("x-attest-key-id"))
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
        assertTrue(rig.server.calls(SPEND).none { rig.server.kind(it) == "claim" })
    }
}
