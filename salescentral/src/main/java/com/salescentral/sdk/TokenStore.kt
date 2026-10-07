package com.salescentral.sdk

import android.content.Context
import android.content.SharedPreferences

/**
 * Pluggable storage for the user JWT issued by the service.
 *
 * The SDK defaults to [SharedPrefsTokenStore] (app-private
 * `SharedPreferences`). Unlike the iOS Keychain, Android preferences do NOT
 * survive uninstall — for paying users the authoritative recovery path is
 * `restorePurchases()`, which re-links the user by their Google Play
 * purchases (the same way StoreKit entitlements are the authoritative path
 * on iOS). Apps that want test-only storage can implement this interface
 * and pass it in via [SalesConfig].
 */
interface TokenStore {
    fun read(): String?
    fun write(token: String)
    fun clear()

    /**
     * Read/persist the SDK's stable client id (a UUID) used for idempotent
     * user creation. Default implementations are no-ops so custom
     * [TokenStore]s keep compiling — they just don't get cross-launch
     * idempotency until they implement these. The built-in stores do.
     */
    fun readClientId(): String? = null
    fun writeClientId(id: String) {}

    /**
     * Wipe the stored client id so the next create starts a brand-new guest
     * user (a genuine identity reset). Default is a no-op.
     */
    fun clearClientId() {}

    /**
     * Read/persist the device-attestation key id registered with the server
     * (Play Integrity, when `"playIntegrity": true`); mirrors the iOS App
     * Attest keyId slot.
     */
    fun readAttestKeyId(): String? = null
    fun writeAttestKeyId(id: String) {}
    fun clearAttestKeyId() {}

    /**
     * Last `analyticsOnly` the SERVER reported for this platform (SDK 1.3.0).
     * App configuration, not identity: [clear] / [clearClientId] leave it
     * alone. Default: never cached (`null`).
     */
    fun readServerAnalyticsOnly(): Boolean? = null
    fun writeServerAnalyticsOnly(value: Boolean) {}

    /**
     * The Play Integrity protocol the server last advertised in an attest
     * challenge (SDK 1.5.0): how many seconds it trusts a verified device
     * (`0` = it wants a token on every asserted call), or `null` = never
     * advertised (a server older than 1.5 — one token per call, as in 1.4.x).
     * Server configuration, not identity: [clear], [clearClientId] and
     * [clearAttestKeyId] leave it alone. Default: never cached, so a custom
     * store only loses it across launches (the first asserted call after a
     * launch then carries a token and re-learns it).
     */
    fun readServerIntegrityTrust(): Int? = null
    fun writeServerIntegrityTrust(seconds: Int?) {}

    /**
     * When the SDK may next try to create a Play Integrity device key (epoch
     * milliseconds), after this device's Keystore failed to create one (SDK
     * 1.6.1): a broken Keystore is retried weekly, not at every launch — each
     * attempt costs a registration. `null` = no failure on record. A device
     * property, not identity: [clear], [clearClientId] and [clearAttestKeyId]
     * leave it alone. Default: never stored, so a custom store retries once per
     * process.
     */
    fun readDeviceKeyRetryAt(): Long? = null
    fun writeDeviceKeyRetryAt(epochMs: Long?) {}
}

/**
 * Default token store — app-private [SharedPreferences], namespaced to the
 * package name so multiple apps using the SDK on one device don't collide.
 */
class SharedPrefsTokenStore(
    context: Context,
    name: String? = null,
) : TokenStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(
            name ?: "${context.packageName}.centralSales",
            Context.MODE_PRIVATE,
        )

    private companion object {
        const val KEY_TOKEN = "user_token"
        const val KEY_CLIENT_ID = "client_id"
        const val KEY_ATTEST_KEY_ID = "attest_key_id"
        const val KEY_SERVER_ANALYTICS_ONLY = "server_analytics_only"
        const val KEY_SERVER_INTEGRITY_TRUST = "server_integrity_trust_seconds"
        const val KEY_DEVICE_KEY_RETRY_AT = "device_key_retry_at_ms"
    }

    override fun read(): String? = prefs.getString(KEY_TOKEN, null)
    override fun write(token: String) { prefs.edit().putString(KEY_TOKEN, token).apply() }
    override fun clear() { prefs.edit().remove(KEY_TOKEN).apply() }

    override fun readClientId(): String? = prefs.getString(KEY_CLIENT_ID, null)
    override fun writeClientId(id: String) { prefs.edit().putString(KEY_CLIENT_ID, id).apply() }
    override fun clearClientId() { prefs.edit().remove(KEY_CLIENT_ID).apply() }

    override fun readAttestKeyId(): String? = prefs.getString(KEY_ATTEST_KEY_ID, null)
    override fun writeAttestKeyId(id: String) { prefs.edit().putString(KEY_ATTEST_KEY_ID, id).apply() }
    override fun clearAttestKeyId() { prefs.edit().remove(KEY_ATTEST_KEY_ID).apply() }

    override fun readServerAnalyticsOnly(): Boolean? =
        if (prefs.contains(KEY_SERVER_ANALYTICS_ONLY)) prefs.getBoolean(KEY_SERVER_ANALYTICS_ONLY, false) else null
    override fun writeServerAnalyticsOnly(value: Boolean) { prefs.edit().putBoolean(KEY_SERVER_ANALYTICS_ONLY, value).apply() }

    override fun readServerIntegrityTrust(): Int? =
        if (prefs.contains(KEY_SERVER_INTEGRITY_TRUST)) prefs.getInt(KEY_SERVER_INTEGRITY_TRUST, 0) else null
    override fun writeServerIntegrityTrust(seconds: Int?) {
        prefs.edit().apply {
            if (seconds == null) remove(KEY_SERVER_INTEGRITY_TRUST) else putInt(KEY_SERVER_INTEGRITY_TRUST, seconds)
        }.apply()
    }

    override fun readDeviceKeyRetryAt(): Long? =
        if (prefs.contains(KEY_DEVICE_KEY_RETRY_AT)) prefs.getLong(KEY_DEVICE_KEY_RETRY_AT, 0L) else null
    override fun writeDeviceKeyRetryAt(epochMs: Long?) {
        prefs.edit().apply {
            if (epochMs == null) remove(KEY_DEVICE_KEY_RETRY_AT) else putLong(KEY_DEVICE_KEY_RETRY_AT, epochMs)
        }.apply()
    }
}

/** In-memory store — useful for unit tests. */
class InMemoryTokenStore(initial: String? = null) : TokenStore {
    private val lock = Any()
    private var token: String? = initial
    private var clientId: String? = null
    private var attestKeyId: String? = null
    private var serverAnalyticsOnly: Boolean? = null
    private var serverIntegrityTrust: Int? = null
    private var deviceKeyRetryAt: Long? = null

    override fun read(): String? = synchronized(lock) { token }
    override fun write(token: String) = synchronized(lock) { this.token = token }
    override fun clear() = synchronized(lock) { token = null }

    override fun readClientId(): String? = synchronized(lock) { clientId }
    override fun writeClientId(id: String) = synchronized(lock) { clientId = id }
    override fun clearClientId() = synchronized(lock) { clientId = null }

    override fun readAttestKeyId(): String? = synchronized(lock) { attestKeyId }
    override fun writeAttestKeyId(id: String) = synchronized(lock) { attestKeyId = id }
    override fun clearAttestKeyId() = synchronized(lock) { attestKeyId = null }

    override fun readServerAnalyticsOnly(): Boolean? = synchronized(lock) { serverAnalyticsOnly }
    override fun writeServerAnalyticsOnly(value: Boolean) = synchronized(lock) { serverAnalyticsOnly = value }

    override fun readServerIntegrityTrust(): Int? = synchronized(lock) { serverIntegrityTrust }
    override fun writeServerIntegrityTrust(seconds: Int?) = synchronized(lock) { serverIntegrityTrust = seconds }

    override fun readDeviceKeyRetryAt(): Long? = synchronized(lock) { deviceKeyRetryAt }
    override fun writeDeviceKeyRetryAt(epochMs: Long?) = synchronized(lock) { deviceKeyRetryAt = epochMs }
}
