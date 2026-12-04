package com.salescentral.sdk

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

/**
 * [SalesClient.cancelWebSubscription] / [SalesClient.resumeWebSubscription] (and the store's) against
 * the `webSubscriptionCancel` / `webSubscriptionResume` token endpoints: `200 { ok, subscription }`,
 * `404 no_subscription`, `409 not_resumable`.
 */
class WebSubscriptionTest {

    private val now: Instant = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)

    private fun answer(status: String, autoRenewing: Boolean, failed: Int = 0, grace: String? = null) = """
        {"ok":true,"subscription":{"productId":"goai.web.month","displayName":"Premium (month)","status":"$status",
        "isAutoRenewing":$autoRenewing,"expiresAt":"${now.plusSeconds(86_400)}","nextChargeAt":"${now.plusSeconds(86_400)}",
        "gracePeriodExpiresAt":${grace?.let { "\"$it\"" }},"price":{"amount":299,"currency":"RUB"},"failedAttempts":$failed}}
    """.trimIndent()

    private suspend fun bootstrapped(transport: FakeTransport, store: TokenStore = InMemoryTokenStore()): SalesClient {
        val client = TestFixtures.client(transport, store)
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()
        return client
    }

    @Test
    fun `cancel posts an empty body asserted with the user token and returns the subscription`() = runTest {
        val transport = FakeTransport()
        val client = bootstrapped(transport)

        transport.enqueue(200, answer("cancelled", autoRenewing = false))
        val sub = client.cancelWebSubscription()

        val sent = transport.requests.last()
        assertTrue(sent.url.endsWith("/888888888888"))
        assertEquals("POST", sent.method)
        assertEquals("{}", JSONObject(sent.body!!).toString())
        assertEquals("jwt-1", sent.headers["x-user-token"])
        assertEquals("1", sent.headers["x-attest-unsupported"])
        assertEquals("cancelled", sub.status)
        assertFalse(sub.isAutoRenewing)
        assertEquals("goai.web.month", sub.productId)
        assertEquals("Premium (month)", sub.displayName)
        assertEquals(now.plusSeconds(86_400), sub.expiresAt)
        assertEquals("not cleared by the cancel", now.plusSeconds(86_400), sub.nextChargeAt)
        assertEquals(WebPrice(java.math.BigDecimal("299"), "RUB"), sub.price)
        assertEquals(0, sub.failedAttempts)
    }

    @Test
    fun `cancel on a billing_retry subscription keeps the status and only stops the renewal`() = runTest {
        val transport = FakeTransport()
        val client = bootstrapped(transport)
        val grace = now.plusSeconds(2 * 86_400)

        transport.enqueue(200, answer("billing_retry", autoRenewing = false, failed = 1, grace = grace.toString()))
        val sub = client.cancelWebSubscription()

        assertEquals("billing_retry", sub.status)
        assertFalse(sub.isAutoRenewing)
        assertEquals(grace, sub.gracePeriodExpiresAt)
        assertEquals(1, sub.failedAttempts)
    }

    @Test
    fun `resume posts to the resume token`() = runTest {
        val transport = FakeTransport()
        val client = bootstrapped(transport)

        transport.enqueue(200, answer("active", autoRenewing = true))
        val sub = client.resumeWebSubscription()

        assertTrue(transport.requests.last().url.endsWith("/999999999999"))
        assertEquals("POST", transport.requests.last().method)
        assertEquals("jwt-1", transport.requests.last().headers["x-user-token"])
        assertEquals("active", sub.status)
        assertTrue(sub.isAutoRenewing)
    }

    @Test
    fun `404 no_subscription and 409 not_resumable surface as Http with those codes`() = runTest {
        val transport = FakeTransport()
        val store = InMemoryTokenStore()
        val client = bootstrapped(transport, store)

        transport.enqueue(404, """{ "ok": false, "error": "no_subscription" }""")
        try {
            client.cancelWebSubscription()
            fail("expected Http")
        } catch (e: SalesError.Http) {
            assertEquals(404, e.status)
            assertEquals("no_subscription", e.errorCode)
        }

        transport.enqueue(409, """{ "ok": false, "error": "not_resumable" }""")
        try {
            client.resumeWebSubscription()
            fail("expected Http")
        } catch (e: SalesError.Http) {
            assertEquals(409, e.status)
            assertEquals("not_resumable", e.errorCode)
        }
        assertEquals("the session survives", "jwt-1", store.read())
    }

    @Test
    fun `the store re-reads currentSubscription after a cancel and after a resume`() = runTest {
        val transport = FakeTransport()
        val store = SalesStore(TestFixtures.client(transport))
        transport.enqueue(200, TestFixtures.bundleJson())
        transport.enqueue(200, ServerFixtures.currentFreeKassa(now, "active"))
        store.bootstrap(UserContext())
        assertTrue(store.subscription.value!!.subscription!!.isAutoRenewing)

        transport.enqueue(200, answer("cancelled", autoRenewing = false))
        transport.enqueue(200, ServerFixtures.currentFreeKassa(now, "cancelled"))
        val cancelled = store.cancelWebSubscription()
        assertEquals("cancelled", cancelled.status)
        assertTrue(transport.requests[transport.requests.size - 2].url.endsWith("/888888888888"))
        assertTrue(transport.requests.last().url.endsWith("/dddddddddddd"))
        assertEquals("cancelled", store.subscription.value!!.subscription!!.status)
        assertFalse(store.subscription.value!!.subscription!!.isAutoRenewing)

        transport.enqueue(200, answer("active", autoRenewing = true))
        transport.enqueue(200, ServerFixtures.currentFreeKassa(now, "active"))
        assertEquals("active", store.resumeWebSubscription().status)
        assertTrue(transport.requests[transport.requests.size - 2].url.endsWith("/999999999999"))
        assertTrue(transport.requests.last().url.endsWith("/dddddddddddd"))
        assertTrue(store.subscription.value!!.subscription!!.isAutoRenewing)
    }

    @Test
    fun `analytics-only throws InvalidState and sends nothing`() = runTest {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        transport.enqueue(200, TestFixtures.bundleJson(extras = """, "analyticsOnly": true"""))
        client.ensureUser()
        assertTrue(client.analyticsOnly)
        val sent = transport.requests.size

        for (call in listOf<suspend () -> Unit>({ client.cancelWebSubscription() }, { client.resumeWebSubscription() })) {
            try {
                call()
                fail("expected InvalidState")
            } catch (e: SalesError.InvalidState) {
                assertTrue(e.message!!.contains("analytics_only"))
            }
        }
        assertEquals(sent, transport.requests.size)
    }

    @Test
    fun `without the tokens it throws InvalidState and sends nothing`() = runTest {
        val transport = FakeTransport()
        val bare = TestFixtures.tokens.copy(webSubscriptionCancel = null, webSubscriptionResume = null)
        val client = SalesClient(
            SalesConfig(baseUrl = "https://sales.example.com", apiKey = "csk_test", tokens = bare, tokenStore = InMemoryTokenStore()),
            transport,
        )
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()
        val sent = transport.requests.size

        for (call in listOf<suspend () -> Unit>({ client.cancelWebSubscription() }, { client.resumeWebSubscription() })) {
            try {
                call()
                fail("expected InvalidState")
            } catch (e: SalesError.InvalidState) {
                assertTrue(e.message!!.contains("token not configured"))
            }
        }
        assertEquals(sent, transport.requests.size)
    }
}
