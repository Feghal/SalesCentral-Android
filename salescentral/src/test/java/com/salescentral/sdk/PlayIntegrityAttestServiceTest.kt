package com.salescentral.sdk

import android.app.Activity
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.IntegrityDialogRequest
import com.google.android.play.core.integrity.IntegrityManager
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.IntegrityTokenRequest
import com.google.android.play.core.integrity.IntegrityTokenResponse
import com.google.android.play.core.integrity.model.IntegrityErrorCode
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
    fun `the key is a fresh UUID with nothing behind it`() = runTest {
        val service = service(FakeIntegrityManager())
        val a = service.generateKey()
        val b = service.generateKey()
        assertTrue(a != b)
        assertEquals(a, java.util.UUID.fromString(a).toString())
        assertEquals("play_integrity", service.platform)
    }
}
