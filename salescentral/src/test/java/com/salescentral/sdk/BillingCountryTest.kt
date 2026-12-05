package com.salescentral.sdk

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import com.android.billingclient.api.BillingClient.BillingResponseCode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Play account and SIM countries in the user context, and how the connector learns Play's. */
@OptIn(ExperimentalCoroutinesApi::class)
class BillingCountryTest {

    private fun clientWith(play: String?, sim: String?): Pair<SalesClient, FakeTransport> {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        client.playCountry = play
        client.simCountryProvider = { sim }
        return client to transport
    }

    private suspend fun ensureBody(client: SalesClient, transport: FakeTransport): JSONObject {
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()
        return JSONObject(transport.requests.single().body!!)
    }

    @Test
    fun `ensureUser sends both countries upper-cased`() = runTest {
        val (client, transport) = clientWith("ru", "ru")

        val body = ensureBody(client, transport)

        assertEquals("RU", body.getJSONObject("billing").getString("playCountry"))
        assertEquals("RU", body.getJSONObject("billing").getString("simCountry"))
        assertEquals(2, body.getJSONObject("billing").length())
    }

    @Test
    fun `no billing key when neither is known`() = runTest {
        val (client, transport) = clientWith(null, null)

        assertFalse(ensureBody(client, transport).has("billing"))
    }

    @Test
    fun `malformed codes are dropped`() = runTest {
        val (client, transport) = clientWith("RUS", "")
        assertFalse(ensureBody(client, transport).has("billing"))

        val (client2, transport2) = clientWith(null, " kz ")
        val billing = ensureBody(client2, transport2).getJSONObject("billing")
        assertEquals("KZ", billing.getString("simCountry"))
        assertFalse(billing.has("playCountry"))
    }

    @Test
    fun `restorePurchases carries billing`() = runTest {
        val (client, transport) = clientWith("ru", "kz")
        transport.enqueue(200, """{"token":"jwt-2","user":{"id":"u2","premium":{"tier":"free"},"credits":{"balance":0}},"restored":true}""")

        client.restorePurchases(receipts = listOf("""{"platform":"google_play"}"""))

        val billing = JSONObject(transport.requests.single().body!!).getJSONObject("billing")
        assertEquals("RU", billing.getString("playCountry"))
        assertEquals("KZ", billing.getString("simCountry"))
    }

    @Test
    fun `UserContext keeps 1_8_1's parameter order - billing comes after metadata`() {
        // Positional construction and destructuring written against 1.8.1 must still compile and mean the same.
        val ctx = UserContext(null, null, null, null, null, null, null, mapOf("k" to "v"))
        assertEquals(mapOf("k" to "v"), ctx.metadata)
        assertNull(ctx.billing)
        val (_, _, _, _, _, _, _, metadata, billing) = UserContext(metadata = mapOf("a" to 1), billing = BillingContext("RU", null))
        assertEquals(mapOf("a" to 1), metadata)
        assertEquals("RU", billing!!.playCountry)
    }

    @Test
    fun `an explicit context without billing sends none`() = runTest {
        val (client, transport) = clientWith("ru", "ru")
        transport.enqueue(200, TestFixtures.bundleJson())

        client.ensureUser(UserContext(push = PushContext(token = "t")))

        assertFalse(JSONObject(transport.requests.single().body!!).has("billing"))
    }

    // ------------------------------------------------------------------
    // The connector
    // ------------------------------------------------------------------

    private fun rig(test: TestScope, play: FakePlayStore = FakePlayStore()) = BillingTestRig(test, play = play)

    @Test
    fun `playCountry returns Play's country and remembers it on this device`() = runTest {
        val play = FakePlayStore().apply { billingCountry = "ru" }
        val rig = rig(this, play)

        val country = rig.connector.playCountry(3_000)

        assertEquals("RU", country)
        assertEquals("RU", rig.client.deviceLocal.getString("play_country"))
        assertEquals("RU", rig.client.playCountry)
        rig.close()
    }

    @Test
    fun `BILLING_UNAVAILABLE answers the remembered country`() = runTest {
        val play = FakePlayStore().apply { billingCountryCode = BillingResponseCode.BILLING_UNAVAILABLE }
        val rig = rig(this, play)
        assertNull(rig.connector.playCountry(3_000))

        rig.client.deviceLocal.put(mapOf("play_country" to "DE"))
        val second = rig(this, FakePlayStore().apply { billingCountryCode = BillingResponseCode.BILLING_UNAVAILABLE })
        second.client.deviceLocal.put(mapOf("play_country" to "DE"))
        assertEquals("DE", second.connector.playCountry(3_000))
        rig.close()
        second.close()
    }

    @Test
    fun `a Play that never answers gives up after waitMs and reports the late answer`() = runTest {
        val play = FakePlayStore().apply { hangBillingCountry = true }
        val rig = rig(this, play)
        val late = mutableListOf<String>()
        rig.connector.onPlayCountry = { late += it }
        var result: String? = "unset"

        launch { result = rig.connector.playCountry(3_000) }
        advanceTimeBy(3_001)
        runCurrent()
        assertNull(result)
        assertTrue(late.isEmpty())

        play.lateBillingCountry.complete("ru")
        runCurrent()

        assertEquals(listOf("RU"), late)
        assertEquals("RU", rig.client.playCountry)
        rig.close()
    }
}
