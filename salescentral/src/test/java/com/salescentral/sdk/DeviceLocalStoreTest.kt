package com.salescentral.sdk

import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * SDK 1.6.2 (droid T3 fix round 3, N5): what the SDK knows about THIS device's
 * Keystore — when to retry creating a device key, how often its key failed —
 * lives in `Context.getNoBackupFilesDir()`, which Android's Auto Backup never
 * carries, not in the app's SharedPreferences, which it does. A backup
 * restored onto another phone therefore starts with none of it.
 */
class DeviceLocalStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `values persist for this install`() {
        val file = File(tmp.newFolder("no_backup"), "salescentral-device.properties")
        FileDeviceLocalStore(file).put(mapOf("retryAt" to 42L, "key" to "key-1"))

        val reopened = FileDeviceLocalStore(file) // the next process
        assertEquals(42L, reopened.getLong("retryAt"))
        assertEquals("key-1", reopened.getString("key"))
        reopened.put(mapOf("retryAt" to null))
        assertNull(FileDeviceLocalStore(file).getLong("retryAt"))
        assertEquals("key-1", FileDeviceLocalStore(file).getString("key"))
    }

    @Test
    fun `a restored install starts empty`() {
        FileDeviceLocalStore(File(tmp.newFolder("phone_a"), "salescentral-device.properties")).put(mapOf("retryAt" to 42L))

        val otherPhone = FileDeviceLocalStore(File(tmp.newFolder("phone_b"), "salescentral-device.properties"))

        assertNull(otherPhone.getLong("retryAt"))
    }

    @Test
    fun `a damaged file reads as empty and is rewritten`() {
        val file = File(tmp.newFolder("no_backup"), "salescentral-device.properties")
        file.writeBytes(byteArrayOf(0x00, 0x7f, 0x5c, 0x75, 0x5a)) // not a properties file
        val store = FileDeviceLocalStore(file)

        assertNull(store.getLong("retryAt"))
        store.put(mapOf("retryAt" to 7L))
        assertEquals(7L, FileDeviceLocalStore(file).getLong("retryAt"))
    }

    @Test
    fun `the client keeps its device state in the no-backup directory`() {
        val noBackup = tmp.newFolder("no_backup")
        val context = object : ContextWrapper(null) {
            override fun getNoBackupFilesDir(): File = noBackup
        }
        val client = SalesClient(TestFixtures.config(InMemoryTokenStore()), FakeTransport(), androidContext = context)

        client.deviceLocal.put(mapOf("probe" to 1L))

        assertTrue(File(noBackup, "salescentral-device.properties").isFile)
    }

    @Test
    fun `the token store drops the retry date 1_6_1 kept in the backed-up preferences`() {
        val prefs = MapPrefs().apply { edit().putLong("device_key_retry_at_ms", 123L).putString("user_token", "jwt").apply() }
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getPackageName() = "com.example.app"
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }

        val store = SharedPrefsTokenStore(context)

        assertFalse(prefs.contains("device_key_retry_at_ms"))
        assertEquals("the session is untouched", "jwt", store.read())
    }

    /** SharedPreferences over a map, as a ContextWrapper hands them out. */
    private class MapPrefs : SharedPreferences {
        val values = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?) = values[key] as String? ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = values[key] as Int? ?: defValue
        override fun getLong(key: String?, defValue: Long) = values[key] as Long? ?: defValue
        override fun getFloat(key: String?, defValue: Float) = values[key] as Float? ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = values[key] as Boolean? ?: defValue
        override fun contains(key: String?) = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val changes = mutableMapOf<String, Any?>()
            val removed = mutableSetOf<String>()
            override fun putString(key: String, value: String?) = apply { changes[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { changes[key] = values }
            override fun putInt(key: String, value: Int) = apply { changes[key] = value }
            override fun putLong(key: String, value: Long) = apply { changes[key] = value }
            override fun putFloat(key: String, value: Float) = apply { changes[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value }
            override fun remove(key: String) = apply { removed += key }
            override fun clear() = apply { removed += values.keys }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removed.forEach { values.remove(it) }
                values.putAll(changes)
            }
        }
    }
}
