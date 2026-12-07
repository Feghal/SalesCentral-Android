package com.salescentral.sdk

import android.app.Activity
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.IntegrityDialogRequest
import com.google.android.play.core.integrity.IntegrityManager
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.IntegrityTokenRequest
import com.google.android.play.core.integrity.IntegrityTokenResponse
import com.google.android.play.core.integrity.model.IntegrityErrorCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * [PlayIntegrityAttestService] over a fake [IntegrityManager] (Play's own
 * interface; answers are real `Task`s from play-services-tasks and real
 * `IntegrityServiceException`s): the token it hands the server, the nonce
 * that binds it to the request, and what a Play Integrity error does — a
 * transient one is retried on the same request, anything else surfaces with
 * its code (audit I1 / M6). The server-side verdict ("bad verdict") is
 * covered in [AttestTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayIntegrityAttestServiceTest {

    private class FakeIntegrityManager : IntegrityManager {
        val nonces = mutableListOf<String>()
        /** Answer per request, in order; the last one repeats. */
        val answers = ArrayDeque<() -> Task<IntegrityTokenResponse>>()

        override fun requestIntegrityToken(request: IntegrityTokenRequest): Task<IntegrityTokenResponse> {
            nonces += request.nonce()
            val next = if (answers.size > 1) answers.removeFirst() else answers.first()
            return next()
        }

        override fun showDialog(request: IntegrityDialogRequest): Task<Int> = Tasks.forResult(0)
    }

    private fun token(value: String): () -> Task<IntegrityTokenResponse> = {
        Tasks.forResult(
            object : IntegrityTokenResponse() {
                override fun token(): String = value

                @Suppress("OVERRIDE_DEPRECATION")
                override fun showDialog(activity: Activity, requestCode: Int): Task<Int> = Tasks.forResult(0)
            },
        )
    }

    /** Play's own exception for [code] (its constructor is package-private). */
    private fun failure(code: Int): () -> Task<IntegrityTokenResponse> = {
        val ctor = IntegrityServiceException::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Throwable::class.java,
        )
        ctor.isAccessible = true
        Tasks.forException(ctor.newInstance(code, false, null))
    }

    private val hash = MessageDigest.getInstance("SHA-256").digest("challenge+body".toByteArray())

    private fun service(manager: FakeIntegrityManager) =
        PlayIntegrityAttestService(manager, retryDelaysMs = longArrayOf(0, 0))

    @Test
    fun `the token is Play's, requested with the request hash as base64url nonce`() = runTest {
        val manager = FakeIntegrityManager().apply { answers += token("integrity-token-1") }

        val signed = service(manager).generateAssertion("key-1", hash)

        assertArrayEquals("integrity-token-1".toByteArray(), signed)
        assertEquals(
            listOf(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash)),
            manager.nonces,
        )
    }

    @Test
    fun `a transient error is retried on the same request`() = runTest {
        for (code in listOf(
            IntegrityErrorCode.NETWORK_ERROR, IntegrityErrorCode.GOOGLE_SERVER_UNAVAILABLE,
            IntegrityErrorCode.CLIENT_TRANSIENT_ERROR, IntegrityErrorCode.INTERNAL_ERROR,
        )) {
            val manager = FakeIntegrityManager().apply {
                answers += failure(code)
                answers += token("integrity-token-2")
            }

            val signed = service(manager).generateAssertion("key-1", hash)

            assertArrayEquals("$code", "integrity-token-2".toByteArray(), signed)
            assertEquals("$code: one retry", 2, manager.nonces.size)
            assertEquals("$code: the same request again", 1, manager.nonces.toSet().size)
        }
    }

    @Test
    fun `a transient error that persists surfaces after three attempts, with its code`() = runTest {
        val manager = FakeIntegrityManager().apply { answers += failure(IntegrityErrorCode.NETWORK_ERROR) }

        val thrown = runCatching { service(manager).generateAssertion("key-1", hash) }.exceptionOrNull()

        assertEquals(3, manager.nonces.size)
        val network = thrown as SalesError.Network
        assertEquals(IntegrityErrorCode.NETWORK_ERROR, network.integrityErrorCode)
        assertTrue(network.message!!, network.message!!.contains("play_integrity: NETWORK_ERROR (-3)"))
    }

    @Test
    fun `a quota or a device problem is not retried`() = runTest {
        for (code in listOf(
            IntegrityErrorCode.TOO_MANY_REQUESTS, IntegrityErrorCode.PLAY_STORE_NOT_FOUND,
            IntegrityErrorCode.PLAY_STORE_VERSION_OUTDATED, IntegrityErrorCode.CANNOT_BIND_TO_SERVICE,
        )) {
            val manager = FakeIntegrityManager().apply { answers += failure(code) }

            val thrown = runCatching { service(manager).attestKey("key-1", hash) }.exceptionOrNull()

            assertEquals("$code: one request", 1, manager.nonces.size)
            assertEquals("$code", code, (thrown as SalesError.Network).integrityErrorCode)
        }
    }

    @Test
    fun `a token request Play never answers times out after 25 s and is not retried`() = runTest {
        // Fix round 1, I-3: the request runs inside the one-at-a-time turn for
        // asserted calls, so a hang used to stall every bootstrap, spend and upload.
        val manager = FakeIntegrityManager().apply { answers += { TaskCompletionSource<IntegrityTokenResponse>().task } }

        val startedAt = currentTime
        val thrown = runCatching { service(manager).generateAssertion("key-1", hash) }.exceptionOrNull()

        assertEquals(PlayIntegrityAttestService.REQUEST_TIMEOUT_MS, currentTime - startedAt)
        assertEquals(1, manager.nonces.size)
        val network = thrown as SalesError.Network
        assertEquals("a Play Integrity failure without a code of its own", 0, network.integrityErrorCode)
        assertTrue(network.message!!, network.message!!.contains("timed out"))
    }

    @Test
    fun `a hung token request frees the turn for the next asserted call`() = runTest {
        val manager = FakeIntegrityManager().apply {
            answers += { TaskCompletionSource<IntegrityTokenResponse>().task } // the first request hangs
            answers += token("integrity-token-2")
        }
        val store = InMemoryTokenStore(initial = "user-jwt").apply { writeAttestKeyId("key-1") }
        val transport = FakeTransport().apply {
            responder = { req ->
                when {
                    req.url.endsWith("/222222222222") -> HttpTransport.Response(200, """{ "challenge": "Y2hhbGxlbmdl" }""".toByteArray())
                    req.url.endsWith("/eeeeeeeeeeee") -> HttpTransport.Response(200, """{ "balance": 5, "locked": 0 }""".toByteArray())
                    else -> null
                }
            }
        }
        val client = SalesClient(TestFixtures.config(store), transport, attestService = service(manager))

        val first = async { runCatching { client.spendCredits(1, "a") } }
        val second = async { runCatching { client.spendCredits(1, "b") } }

        assertTrue("the hung one fails", first.await().exceptionOrNull() is SalesError.Network)
        assertEquals("the queued one goes through", 5, second.await().getOrNull()?.balance)
    }

    @Test
    fun `the key is a fresh UUID with nothing behind it`() = runTest {
        val service = service(FakeIntegrityManager())
        val a = service.generateKey()
        val b = service.generateKey()
        assertTrue(a != b)
        assertEquals(a, java.util.UUID.fromString(a).toString())
        assertEquals("play_integrity", service.platform)
    }

    // ------------------------------------------------------------------
    // 1.6.0: the device key (Android Keystore on a phone; a software store here)
    // ------------------------------------------------------------------

    /**
     * [DeviceKeys] over java.security, like the Keystore's EC P-256 signing
     * keys. Records the thread of every call (the Keystore is a blocking IPC),
     * and fails reads or signatures on demand, as a busy Keystore does.
     */
    private class SoftwareDeviceKeys(var broken: Boolean = false) : DeviceKeys {
        val pairs = java.util.Collections.synchronizedMap(mutableMapOf<String, java.security.KeyPair>())
        val threads = java.util.Collections.synchronizedList(mutableListOf<String>())
        var failReads: Exception? = null
        var failSigns: Exception? = null
        private fun called() { threads += Thread.currentThread().name }
        override fun generate(alias: String): ByteArray {
            called()
            if (broken) throw java.security.ProviderException("keystore unavailable")
            val pair = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            pairs[alias] = pair
            return pair.public.encoded
        }
        override fun publicKey(alias: String): ByteArray? {
            called()
            failReads?.let { throw it }
            return pairs[alias]?.public?.encoded
        }
        override fun sign(alias: String, data: ByteArray): ByteArray? {
            called()
            failSigns?.let { throw it }
            return pairs[alias]?.let { pair ->
                java.security.Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(data); sign() }
            }
        }
        override fun delete(alias: String) {
            called()
            pairs.remove(alias)
        }
    }

    @Test
    fun `Keystore work runs on the IO dispatcher, never on the caller's thread`() = runTest {
        val io = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "keystore-io") }
        try {
            val keys = SoftwareDeviceKeys()
            val service = PlayIntegrityAttestService(
                FakeIntegrityManager(), retryDelaysMs = longArrayOf(0, 0), deviceKeys = keys, io = io.asCoroutineDispatcher(),
            )
            val keyId = service.generateKey()
            service.createDeviceKey(keyId)
            service.deviceKeyPublic(keyId)
            service.signWithDeviceKey(keyId, ByteArray(32))
            service.deleteDeviceKey(keyId)

            assertEquals("generate, read, sign, delete", 4, keys.threads.size)
            assertEquals("all of it off the caller's thread", listOf("keystore-io"), keys.threads.distinct())
        } finally {
            io.shutdown()
        }
    }

    @Test
    fun `a Keystore that cannot read right now is not a lost key`() = runTest {
        val keys = SoftwareDeviceKeys()
        val service = PlayIntegrityAttestService(FakeIntegrityManager(), retryDelaysMs = longArrayOf(0, 0), deviceKeys = keys)
        val keyId = service.generateKey()
        service.createDeviceKey(keyId)
        keys.failReads = java.security.KeyStoreException("keystore busy")

        val thrown = runCatching { service.deviceKeyPublic(keyId) }.exceptionOrNull()

        assertTrue("an exception, not `no key`: $thrown", thrown is java.security.KeyStoreException)
        keys.failReads = null
        assertEquals("a key that really is not there", null, service.deviceKeyPublic("never-created"))
    }

    @Test
    fun `a Keystore that cannot sign right now does not invalidate the key`() = runTest {
        val keys = SoftwareDeviceKeys()
        val service = PlayIntegrityAttestService(FakeIntegrityManager(), retryDelaysMs = longArrayOf(0, 0), deviceKeys = keys)
        val keyId = service.generateKey()
        service.createDeviceKey(keyId)
        keys.failSigns = java.security.ProviderException("keystore busy")

        val thrown = runCatching { service.signWithDeviceKey(keyId, ByteArray(32)) }.exceptionOrNull()

        assertTrue("$thrown", thrown is java.security.ProviderException)
    }

    @Test
    fun `a replaced device key is deleted`() = runTest {
        val keys = SoftwareDeviceKeys()
        val service = PlayIntegrityAttestService(FakeIntegrityManager(), retryDelaysMs = longArrayOf(0, 0), deviceKeys = keys)
        val keyId = service.generateKey()
        service.createDeviceKey(keyId)

        service.deleteDeviceKey(keyId)
        service.deleteDeviceKey("never-created") // nothing to delete: not an error

        assertEquals(null, service.deviceKeyPublic(keyId))
        assertTrue(keys.pairs.isEmpty())
    }

    @Test
    fun `a device key signs what the server can verify with the registered public key`() = runTest {
        val keys = SoftwareDeviceKeys()
        val service = PlayIntegrityAttestService(FakeIntegrityManager(), retryDelaysMs = longArrayOf(0, 0), deviceKeys = keys)
        val keyId = service.generateKey()
        assertTrue(service.supportsDeviceKey)
        assertEquals("no device key until created", null, service.deviceKeyPublic(keyId))

        val spki = service.createDeviceKey(keyId)!!
        assertArrayEquals(spki, service.deviceKeyPublic(keyId))
        val publicKey = java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(spki))
        assertEquals("EC P-256", 256, (publicKey as java.security.interfaces.ECPublicKey).params.order.bitLength())

        val clientDataHash = MessageDigest.getInstance("SHA-256").digest("challenge‖body".toByteArray())
        val signature = service.signWithDeviceKey(keyId, clientDataHash)
        val verifies = java.security.Signature.getInstance("SHA256withECDSA").run { initVerify(publicKey); update(clientDataHash); verify(signature) }
        assertTrue("SHA256withECDSA (DER) over clientDataHash — what the server checks", verifies)
        assertEquals("one key per key id", 1, keys.pairs.keys.count { it.endsWith(keyId) })
    }

    @Test
    fun `a device key that is gone invalidates the attest key`() = runTest {
        val service = PlayIntegrityAttestService(FakeIntegrityManager(), retryDelaysMs = longArrayOf(0, 0), deviceKeys = SoftwareDeviceKeys())
        val thrown = runCatching { service.signWithDeviceKey("never-created", ByteArray(32)) }.exceptionOrNull()
        assertTrue("$thrown", thrown is AttestKeyInvalidatedException)
    }

    @Test
    fun `a broken Keystore means no device key, not a failure`() = runTest {
        val service = PlayIntegrityAttestService(FakeIntegrityManager(), retryDelaysMs = longArrayOf(0, 0), deviceKeys = SoftwareDeviceKeys(broken = true))
        assertEquals(null, service.createDeviceKey(service.generateKey()))
    }

    // ------------------------------------------------------------------
    // 1.9.1: a phone without Google Play
    // ------------------------------------------------------------------
    // Play Integrity runs through the Play Store and Play services. On a phone
    // without them (a Huawei without Google services, a China-market phone)
    // Play answered INTERNAL_ERROR (-100) or nothing at all (0) — "try again"
    // codes — so the server asked it to retry forever. Asked first, the phone
    // says what is missing, and a server that admits such phones lets it in.

    @Test
    fun `a phone without the Play Store says so at once, without asking Play`() = runTest {
        val manager = FakeIntegrityManager().apply { answers += failure(IntegrityErrorCode.INTERNAL_ERROR) }
        val service = PlayIntegrityAttestService(
            manager, retryDelaysMs = longArrayOf(0, 0), googlePlay = GooglePlayPresence { IntegrityErrorCode.PLAY_STORE_NOT_FOUND },
        )

        val register = runCatching { service.attestKey("key-1", hash) }.exceptionOrNull() as SalesError.Network
        val assert = runCatching { service.generateAssertion("key-1", hash) }.exceptionOrNull() as SalesError.Network

        for (thrown in listOf(register, assert)) {
            assertEquals(IntegrityErrorCode.PLAY_STORE_NOT_FOUND, thrown.integrityErrorCode)
            assertTrue(thrown.message!!, thrown.message!!.contains("play_integrity: PLAY_STORE_NOT_FOUND (-2)"))
        }
        assertEquals("Play is never asked (no 1 s + 3 s retries, no 25 s wait)", 0, manager.nonces.size)
    }

    @Test
    fun `a phone without Play services says so at once`() = runTest {
        val manager = FakeIntegrityManager().apply { answers += token("never-used") }
        val service = PlayIntegrityAttestService(
            manager, retryDelaysMs = longArrayOf(0, 0), googlePlay = GooglePlayPresence { IntegrityErrorCode.PLAY_SERVICES_NOT_FOUND },
        )

        val thrown = runCatching { service.attestKey("key-1", hash) }.exceptionOrNull() as SalesError.Network

        assertEquals(IntegrityErrorCode.PLAY_SERVICES_NOT_FOUND, thrown.integrityErrorCode)
        assertEquals(0, manager.nonces.size)
    }

    @Test
    fun `with Google Play on the phone, Play is asked as before`() = runTest {
        val manager = FakeIntegrityManager().apply { answers += token("integrity-token-3") }
        val service = PlayIntegrityAttestService(manager, retryDelaysMs = longArrayOf(0, 0), googlePlay = GooglePlayPresence { null })

        assertArrayEquals("integrity-token-3".toByteArray(), service.generateAssertion("key-1", hash))
        assertEquals(1, manager.nonces.size)
    }

    @Test
    fun `what is missing, from what the package manager says`() {
        fun missing(store: Boolean?, services: Boolean?): Int? = GooglePlayPresence.fromLookup { pkg ->
            when (pkg) {
                "com.android.vending" -> store
                "com.google.android.gms" -> services
                else -> error("asked about $pkg")
            }
        }.missingCode()

        assertEquals("both installed and enabled", null, missing(store = true, services = true))
        assertEquals(IntegrityErrorCode.PLAY_STORE_NOT_FOUND, missing(store = false, services = true))
        assertEquals(IntegrityErrorCode.PLAY_SERVICES_NOT_FOUND, missing(store = true, services = false))
        assertEquals("neither (a Huawei without Google services)", IntegrityErrorCode.PLAY_STORE_NOT_FOUND, missing(store = false, services = false))
        // The package manager could not answer: never guess "missing" — that
        // would make a phone with Google Play an unverified user. Ask Play.
        assertEquals(null, missing(store = null, services = null))
        assertEquals(null, missing(store = null, services = true))
        assertEquals(IntegrityErrorCode.PLAY_SERVICES_NOT_FOUND, missing(store = null, services = false))
    }

    @Test
    fun `the manifest declares the Google Play packages it looks up`() {
        // Android 11+ hides other apps from a lookup unless the manifest names
        // them in <queries>. Without this, EVERY phone would look like it had
        // no Play Store, and every new user would start unverified.
        val manifest = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(java.io.File("src/main/AndroidManifest.xml"))
        val queried = manifest.getElementsByTagName("queries").let { queries ->
            (0 until queries.length).flatMap { i ->
                val packages = (queries.item(i) as org.w3c.dom.Element).getElementsByTagName("package")
                (0 until packages.length).map { j ->
                    (packages.item(j) as org.w3c.dom.Element).getAttributeNS("http://schemas.android.com/apk/res/android", "name")
                }
            }
        }
        assertTrue("$queried", queried.containsAll(listOf("com.android.vending", "com.google.android.gms")))
    }
}
