package com.salescentral.sdk

import java.io.File
import java.util.Properties

/**
 * What the SDK knows about THIS device and install — its Keystore's
 * behaviour, not the user or the app's data (SDK 1.6.2): when to try creating
 * a Play Integrity device key again, how often the current one failed. It must
 * not travel with a backup: restored onto another phone, a week of "this
 * Keystore cannot make keys" would be a week of a token on every call for no
 * reason. So the default lives in `Context.getNoBackupFilesDir()`, which
 * Android's Auto Backup never carries — unlike the app's SharedPreferences
 * (where [SharedPrefsTokenStore] keeps the session and key id, deliberately).
 */
internal interface DeviceLocalStore {
    fun getLong(key: String): Long?
    fun getString(key: String): String?

    /** Writes every entry at once; a null value removes its key. */
    fun put(values: Map<String, Any?>)
}

/**
 * [DeviceLocalStore] in one small properties file. Written rarely (when the
 * Keystore misbehaves), read on asserted calls: loaded once, then served from
 * memory — this process is its only writer. A damaged file reads as empty.
 */
internal class FileDeviceLocalStore(private val file: File) : DeviceLocalStore {
    private val lock = Any()
    private var cache: Properties? = null

    private fun loaded(): Properties = cache ?: Properties().also { p ->
        if (file.isFile) {
            try {
                file.inputStream().use { p.load(it) }
            } catch (e: Exception) {
                p.clear()
            }
        }
        cache = p
    }

    override fun getLong(key: String): Long? = synchronized(lock) { loaded().getProperty(key)?.toLongOrNull() }

    override fun getString(key: String): String? = synchronized(lock) { loaded().getProperty(key) }

    override fun put(values: Map<String, Any?>) {
        synchronized(lock) {
            val p = loaded()
            for ((k, v) in values) if (v == null) p.remove(k) else p.setProperty(k, v.toString())
            try {
                file.parentFile?.mkdirs()
                val tmp = File(file.path + ".tmp")
                tmp.outputStream().use { p.store(it, "SalesCentral SDK device state (not backed up)") }
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            } catch (e: Exception) {
                SalesLog.warn(SalesLog.Category.SDK, "could not save the SDK's device state (${e.javaClass.simpleName}: ${e.message}) — kept for this process")
            }
        }
    }
}

/** [DeviceLocalStore] for this process only: tests, and a client built without a Context. */
internal class InMemoryDeviceLocalStore : DeviceLocalStore {
    private val lock = Any()
    private val values = mutableMapOf<String, String>()

    override fun getLong(key: String): Long? = synchronized(lock) { values[key]?.toLongOrNull() }
    override fun getString(key: String): String? = synchronized(lock) { values[key] }
    override fun put(values: Map<String, Any?>) = synchronized(lock) {
        for ((k, v) in values) if (v == null) this.values.remove(k) else this.values[k] = v.toString()
    }
}
