package com.salescentral.sdk

import com.google.android.play.core.integrity.IntegrityManager
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.IntegrityTokenRequest
import com.google.android.play.core.integrity.model.IntegrityErrorCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Abstraction over hardware device attestation, mirroring the iOS SDK's
 * `AppAttestServicing` (backed there by Apple App Attest).
 *
 * On Android the production implementation is [PlayIntegrityAttestService]
 * (Google Play Integrity), enabled by setting `"playIntegrity": true` in
 * `SalesCentral.json` — the server must have the app's Google Play service
 * account configured (admin → App Detail → Google Play card).
 *
 * When disabled (the default) the SDK sends money-touching calls with the
 * explicit `x-attest-unsupported` signal instead of an assertion, and the
 * server admits the session as a **sandbox identity**: a separate user
 * with play-money credits, excluded from production analytics — exactly
 * how the iOS Simulator behaves.
 */
interface DeviceAttestService {
    val isSupported: Boolean

    /**
     * Wire identifier of the attestation scheme, sent with key
     * registration so the server picks the right verifier. Null means the
     * server default (Apple App Attest).
     */
    val platform: String? get() = null

    /** Generate a hardware-backed key; returns its key id. */
    suspend fun generateKey(): String

    /** Have the platform attest the key; returns the attestation object. */
    suspend fun attestKey(keyId: String, clientDataHash: ByteArray): ByteArray

    /** Sign one request; returns the assertion object. */
    suspend fun generateAssertion(keyId: String, clientDataHash: ByteArray): ByteArray

    /**
     * 1.6.0: whether this service can hold a DEVICE KEY for a key id — a
     * non-exportable signing key (Android Keystore) the server binds into the
     * key's registration verdict, so that calls riding the server's trust can
     * prove they come from this very device. Default: no.
     */
    val supportsDeviceKey: Boolean get() = false

    /**
     * 1.6.0: create [keyId]'s device key; returns its public key (X.509
     * SubjectPublicKeyInfo DER, EC P-256), or null when it cannot (the call
     * then goes on without one, as before 1.6.0). `suspend` since 1.6.1: Keystore
     * work is a blocking IPC and must not run on the caller's (possibly main)
     * thread.
     */
    suspend fun createDeviceKey(keyId: String): ByteArray? = null

    /**
     * 1.6.0: the public key (SPKI DER) of [keyId]'s device key, or null when it
     * has none. Since 1.6.1 it THROWS when it cannot tell right now (a busy or
     * failing Keystore): a key that cannot be read is not a lost key.
     */
    suspend fun deviceKeyPublic(keyId: String): ByteArray? = null

    /**
     * 1.6.0: sign [data] (ECDSA with SHA-256, DER) with [keyId]'s device key.
     * Throws [AttestKeyInvalidatedException] when the key is gone (or the
     * platform invalidated it for good); any other exception is transient.
     */
    suspend fun signWithDeviceKey(keyId: String, data: ByteArray): ByteArray =
        throw AttestKeyInvalidatedException("no device key for $keyId")

    /** 1.6.1: delete [keyId]'s device key (a replaced or orphaned key). Nothing to delete is not an error. */
    suspend fun deleteDeviceKey(keyId: String) {}
}

/**
 * Where device keys live: the Android Keystore in an app, a software key in
 * the JVM tests (the Keystore provider does not exist there).
 */
internal interface DeviceKeys {
    /** Create (or replace) the key under [alias]; returns its SPKI DER. Throws when the platform cannot. */
    fun generate(alias: String): ByteArray
    /** The key's SPKI DER, or null when there is no key under [alias]; throws when the store cannot tell right now. */
    fun publicKey(alias: String): ByteArray?
    /**
     * ECDSA-SHA256 (DER) over [data], or null when there is no usable key under
     * [alias] (none, or invalidated for good); throws on a transient failure.
     */
    fun sign(alias: String, data: ByteArray): ByteArray?
    /** Delete the key under [alias], if any. */
    fun delete(alias: String)
}

/**
 * EC P-256 signing keys in the Android Keystore — generated inside it, never
 * exportable, not carried by backups (a restored install gets a new one and
 * registers it). TEE-backed by default; StrongBox would add tens to hundreds
 * of milliseconds to every signed call for no gain against what this key is
 * for (proving a call comes from the device that registered it).
 */
internal class AndroidKeystoreDeviceKeys : DeviceKeys {
    private fun keyStore() = java.security.KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun generate(alias: String): ByteArray {
        val generator = java.security.KeyPairGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        generator.initialize(
            android.security.keystore.KeyGenParameterSpec.Builder(alias, android.security.keystore.KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                .setDigests(android.security.keystore.KeyProperties.DIGEST_SHA256)
                .build(),
        )
        return generator.generateKeyPair().public.encoded
    }

    // A key that is not there (containsAlias false) is gone: null. A store that
    // fails to answer (a busy keystore daemon, an IPC error) throws — the
    // caller keeps the key and fails the call, retryable (1.6.1: such failures
    // used to read as a lost key and replace it, a registration each time).

    override fun publicKey(alias: String): ByteArray? {
        val store = keyStore()
        if (!store.containsAlias(alias)) return null
        return store.getCertificate(alias)?.publicKey?.encoded
            ?: throw java.security.KeyStoreException("no certificate under $alias")
    }

    override fun sign(alias: String, data: ByteArray): ByteArray? {
        val store = keyStore()
        if (!store.containsAlias(alias)) return null
        val entry = try {
            store.getEntry(alias, null)
        } catch (e: java.security.UnrecoverableKeyException) {
            return null // the platform says the key cannot be recovered: gone for good
        }
        val key = (entry as? java.security.KeyStore.PrivateKeyEntry)?.privateKey
            ?: throw java.security.KeyStoreException("no private key under $alias")
        return try {
            java.security.Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(data)
                sign()
            }
        } catch (e: android.security.keystore.KeyPermanentlyInvalidatedException) {
            null
        }
    }

    override fun delete(alias: String) {
        keyStore().deleteEntry(alias)
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
    }
}

/**
 * Thrown by a [DeviceAttestService]'s [DeviceAttestService.generateAssertion]
 * when its stored key can no longer sign — a hardware-backed key the platform
 * lost (a restore, a key rotation). The client then registers ONE new key
 * and signs once more.
 *
 * Any other failure keeps the key (1.4.2, the Android port of the Swift
 * SDK's 130fbfa): a new key costs a fresh attestation and leaves an orphaned
 * device record on the server, and the user's session token is bound to the
 * old key, so replacing it on a transient error (offline, a quota, a busy
 * Google, a busy Keystore) only multiplied the failures. [PlayIntegrityAttestService]
 * throws this only for its DEVICE KEY (1.6.0) — gone from the Keystore, or
 * invalidated by it for good; its key id is a UUID nothing on the device can
 * invalidate, and the server says when it no longer knows one
 * (`401 unknown_attest_key`), whereupon the client re-registers.
 */
class AttestKeyInvalidatedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Default service: attestation off (see [DeviceAttestService] docs — the
 * session runs as a sandbox identity).
 */
class UnsupportedAttestService : DeviceAttestService {
    override val isSupported: Boolean get() = false
    override suspend fun generateKey(): String = throw SalesError.AttestUnsupported()
    override suspend fun attestKey(keyId: String, clientDataHash: ByteArray): ByteArray =
        throw SalesError.AttestUnsupported()
    override suspend fun generateAssertion(keyId: String, clientDataHash: ByteArray): ByteArray =
        throw SalesError.AttestUnsupported()
}

/**
 * Production attestation backed by Google Play Integrity (classic
 * requests).
 *
 * Play Integrity has no hardware key handle, so the "key" is a locally
 * minted UUID and both the registration attestation and every assertion
 * are fresh integrity tokens whose `nonce` is the base64url-encoded
 * clientDataHash — which binds each token to the exact challenge + request
 * body, the same recipe App Attest uses. The server decodes tokens with
 * Google's Play Integrity API (or locally, with the app's response keys) and
 * checks the verdicts + nonce.
 *
 * Since 1.6.0 a token is minted only when the server asks for one: a 2026-10
 * server trusts a verified device for a while (24 h by default) for calls
 * signed by its DEVICE KEY — an Android Keystore EC P-256 key this service
 * creates and the server binds into the key's registration verdict — so most
 * asserted calls carry a local signature instead of a token, and a typical
 * active device needs about one token a day ([SalesClient]'s trust-first
 * calls). Classic, not standard, requests on purpose: Google meters classic
 * requests and standard *preparations* against the same daily token quota,
 * and standard tokens can only be decoded on Google's servers (a second
 * quota) — with a token a day, classic plus local decryption is the cheapest
 * (developer.android.com/google/play/integrity/setup, "Daily quota").
 *
 * A transient Play Integrity error (`NETWORK_ERROR`, `GOOGLE_SERVER_UNAVAILABLE`,
 * `CLIENT_TRANSIENT_ERROR`, `INTERNAL_ERROR` — Google's "retry" codes,
 * developer.android.com/google/play/integrity/error-codes) is retried twice
 * (after 1 s and 3 s); `TOO_MANY_REQUESTS` is not (a daily quota does not
 * clear in seconds — retrying only spends more of it). A failure surfaces as
 * [SalesError.Network] whose message names the code (`play_integrity:
 * TOO_MANY_REQUESTS (-8): …`, [SalesError.Network.integrityErrorCode]
 * set); the key is never replaced for it (see [AttestKeyInvalidatedException]).
 * A request Play never answers is given up after 25 s
 * ([REQUEST_TIMEOUT_MS]), not retried, and surfaces with code 0.
 */
class PlayIntegrityAttestService internal constructor(
    private val manager: IntegrityManager,
    /** Waits before each retry of a transient error; the tests pass zeros. */
    private val retryDelaysMs: LongArray = TRANSIENT_RETRY_DELAYS_MS,
    /** The Android Keystore; the JVM tests pass a software store. */
    private val deviceKeys: DeviceKeys = AndroidKeystoreDeviceKeys(),
    /** Where Keystore work runs (it blocks on an IPC); the tests pass a named thread. */
    private val io: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
    /**
     * Whether the Play Store and Play services are on the phone (1.9.1),
     * asked before every token request; the tests pass a fixed answer.
     */
    private val googlePlay: GooglePlayPresence = GooglePlayPresence { null },
) : DeviceAttestService {

    constructor(context: android.content.Context) : this(
        IntegrityManagerFactory.create(context.applicationContext),
        googlePlay = GooglePlayPresence.of(context),
    )

    override val isSupported: Boolean get() = true
    override val platform: String get() = "play_integrity"

    override suspend fun generateKey(): String = java.util.UUID.randomUUID().toString()

    // ---- 1.6.0: the device key -------------------------------------------
    // An EC P-256 key in the Android Keystore under an alias derived from the
    // key id. Registered with the key's verdict; it signs the calls that ride
    // the server's trust, which is what makes that trust worthless to anyone
    // who copies the session off the phone.

    override val supportsDeviceKey: Boolean get() = true

    // Every Keystore call below is a blocking IPC (generating a key in the TEE
    // can take hundreds of milliseconds): it runs on [io], never on the
    // caller's thread, which may be the main thread (1.6.1).

    override suspend fun createDeviceKey(keyId: String): ByteArray? = withContext(io) {
        try {
            deviceKeys.generate(alias(keyId))
        } catch (e: Exception) {
            // Some devices ship a broken Keystore. Without a device key the SDK
            // carries a token on every call, as before 1.6.0 (and tries again in
            // a week — SalesClient).
            SalesLog.warn(SalesLog.Category.SDK, "Android Keystore could not create a device key (${e.javaClass.simpleName}: ${e.message}) — a Play Integrity token on every call")
            null
        }
    }

    /** Null when there is no device key; an exception when the Keystore cannot tell right now (not a lost key). */
    override suspend fun deviceKeyPublic(keyId: String): ByteArray? = withContext(io) { deviceKeys.publicKey(alias(keyId)) }

    /** [AttestKeyInvalidatedException] when the key is gone for good; any other failure is transient and surfaces as it is. */
    override suspend fun signWithDeviceKey(keyId: String, data: ByteArray): ByteArray =
        withContext(io) { deviceKeys.sign(alias(keyId), data) }
            ?: throw AttestKeyInvalidatedException("the device key for $keyId is gone")

    override suspend fun deleteDeviceKey(keyId: String) {
        withContext(io) {
            try {
                deviceKeys.delete(alias(keyId))
            } catch (e: Exception) {
                SalesLog.warn(SalesLog.Category.SDK, "Android Keystore could not delete a replaced device key (${e.javaClass.simpleName}: ${e.message})")
            }
        }
    }

    private fun alias(keyId: String) = "salescentral.integrity.$keyId"

    override suspend fun attestKey(keyId: String, clientDataHash: ByteArray): ByteArray =
        requestToken(clientDataHash)

    override suspend fun generateAssertion(keyId: String, clientDataHash: ByteArray): ByteArray =
        requestToken(clientDataHash)

    private suspend fun requestToken(clientDataHash: ByteArray): ByteArray {
        // A phone without the Play Store or Play services: say which, with
        // Google's code for it, instead of asking Play — which answers such a
        // phone with a "try again" code (or not at all) that no retry fixes.
        withContext(io) { googlePlay.missingCode() }?.let { code ->
            throw SalesError.Network(
                "play_integrity: ${codeName(code)} ($code): " +
                    (if (code == IntegrityErrorCode.PLAY_STORE_NOT_FOUND) "the Play Store" else "Google Play services") +
                    " is not installed or is disabled on this phone",
                integrityErrorCode = code,
            )
        }
        // Classic-request nonce: base64 URL-safe, no padding/wrap. The server
        // recomputes exactly this from the challenge + body it received.
        val nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(clientDataHash)
        var attempt = 0
        while (true) {
            try {
                return requestOnce(nonce)
            } catch (failure: IntegrityFailure) {
                val code = failure.code
                if (code != null && code in TRANSIENT_CODES && attempt < retryDelaysMs.size) {
                    SalesLog.warn(SalesLog.Category.SDK, "Play Integrity ${codeName(code)} ($code) — retrying")
                    delay(retryDelaysMs[attempt++])
                    continue
                }
                throw SalesError.Network(
                    "play_integrity: ${code?.let { "${codeName(it)} ($it)" } ?: "error"}: ${failure.message}",
                    integrityErrorCode = code ?: 0,
                )
            }
        }
    }

    /**
     * One classic request, bounded by [REQUEST_TIMEOUT_MS]. Completes on
     * Play's own thread — no hop through the main thread.
     */
    private suspend fun requestOnce(nonce: String): ByteArray =
        withTimeoutOrNull(REQUEST_TIMEOUT_MS) { requestUnbounded(nonce) }
            ?: throw IntegrityFailure(code = null, message = "timed out after ${REQUEST_TIMEOUT_MS / 1000} s")

    private suspend fun requestUnbounded(nonce: String): ByteArray = suspendCancellableCoroutine { cont ->
        manager.requestIntegrityToken(IntegrityTokenRequest.builder().setNonce(nonce).build())
            .addOnCompleteListener(DirectExecutor) { task ->
                if (task.isSuccessful) {
                    cont.resume(task.result.token().toByteArray(Charsets.UTF_8))
                } else {
                    val error = task.exception
                    cont.resumeWithException(
                        IntegrityFailure(
                            code = (error as? IntegrityServiceException)?.errorCode,
                            message = error?.message ?: if (task.isCanceled) "cancelled" else "failed",
                        ),
                    )
                }
            }
    }

    /** A failed classic request, with Play's `IntegrityErrorCode` when there is one. */
    private class IntegrityFailure(val code: Int?, message: String) : Exception(message)

    private object DirectExecutor : java.util.concurrent.Executor {
        override fun execute(command: Runnable) = command.run()
    }

    internal companion object {
        /** Google's "retry with an exponential backoff" codes, minus TOO_MANY_REQUESTS. */
        val TRANSIENT_CODES: Set<Int> = setOf(
            IntegrityErrorCode.NETWORK_ERROR,
            IntegrityErrorCode.GOOGLE_SERVER_UNAVAILABLE,
            IntegrityErrorCode.CLIENT_TRANSIENT_ERROR,
            IntegrityErrorCode.INTERNAL_ERROR,
        )

        /**
         * Short, because asserted calls take turns: a call retrying here holds
         * up every other asserted call behind it.
         */
        val TRANSIENT_RETRY_DELAYS_MS: LongArray = longArrayOf(1_000, 3_000)

        /**
         * How long one classic token request may take (fix round 1, I-3). Google
         * says classic requests take "a few seconds"; one Play never answers
         * used to hold the asserted-call turn — every bootstrap, spend and
         * upload — for the life of the process. Not retried in the call.
         */
        const val REQUEST_TIMEOUT_MS: Long = 25_000

        fun codeName(code: Int): String = when (code) {
            IntegrityErrorCode.API_NOT_AVAILABLE -> "API_NOT_AVAILABLE"
            IntegrityErrorCode.PLAY_STORE_NOT_FOUND -> "PLAY_STORE_NOT_FOUND"
            IntegrityErrorCode.NETWORK_ERROR -> "NETWORK_ERROR"
            IntegrityErrorCode.PLAY_STORE_ACCOUNT_NOT_FOUND -> "PLAY_STORE_ACCOUNT_NOT_FOUND"
            IntegrityErrorCode.APP_NOT_INSTALLED -> "APP_NOT_INSTALLED"
            IntegrityErrorCode.PLAY_SERVICES_NOT_FOUND -> "PLAY_SERVICES_NOT_FOUND"
            IntegrityErrorCode.APP_UID_MISMATCH -> "APP_UID_MISMATCH"
            IntegrityErrorCode.TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS"
            IntegrityErrorCode.CANNOT_BIND_TO_SERVICE -> "CANNOT_BIND_TO_SERVICE"
            IntegrityErrorCode.NONCE_TOO_SHORT -> "NONCE_TOO_SHORT"
            IntegrityErrorCode.NONCE_TOO_LONG -> "NONCE_TOO_LONG"
            IntegrityErrorCode.GOOGLE_SERVER_UNAVAILABLE -> "GOOGLE_SERVER_UNAVAILABLE"
            IntegrityErrorCode.NONCE_IS_NOT_BASE64 -> "NONCE_IS_NOT_BASE64"
            IntegrityErrorCode.PLAY_STORE_VERSION_OUTDATED -> "PLAY_STORE_VERSION_OUTDATED"
            IntegrityErrorCode.PLAY_SERVICES_VERSION_OUTDATED -> "PLAY_SERVICES_VERSION_OUTDATED"
            IntegrityErrorCode.CLOUD_PROJECT_NUMBER_IS_INVALID -> "CLOUD_PROJECT_NUMBER_IS_INVALID"
            IntegrityErrorCode.CLIENT_TRANSIENT_ERROR -> "CLIENT_TRANSIENT_ERROR"
            IntegrityErrorCode.INTERNAL_ERROR -> "INTERNAL_ERROR"
            else -> "error"
        }
    }
}

internal object Base64Url {
    // java.util.Base64 (minSdk 26) rather than android.util.Base64 so the
    // pure-JVM unit tests exercise the real implementation.

    /** The server issues challenges base64url-encoded (header-safe). */
    fun decode(s: String): ByteArray? = try {
        var b64 = s.replace('-', '+').replace('_', '/')
        while (b64.length % 4 != 0) b64 += "="
        java.util.Base64.getDecoder().decode(b64)
    } catch (_: Exception) {
        null
    }

    fun encodeStandard(bytes: ByteArray): String =
        java.util.Base64.getEncoder().encodeToString(bytes)
}
