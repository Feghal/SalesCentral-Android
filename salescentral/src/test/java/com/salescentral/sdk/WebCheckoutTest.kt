package com.salescentral.sdk

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/** The bootstrap's `webCheckout` (FreeKassa web products) as `WebCheckout` / `WebProduct`. */
class WebCheckoutTest {

    private fun bundle(webCheckout: String?): String = TestFixtures.bundleJson(
        extras = if (webCheckout == null) "" else """, "webCheckout": $webCheckout""",
    )

    private suspend fun bootstrapped(transport: FakeTransport, json: String?): SalesClient {
        val client = TestFixtures.client(transport)
        transport.enqueue(200, bundle(json))
        client.ensureUser()
        return client
    }

    @Test
    fun `the bootstrap's webCheckout is parsed`() = runTest {
        val client = bootstrapped(FakeTransport(), ServerFixtures.WEB_CHECKOUT_JSON)
        val web = client.webCheckout.value!!
        assertEquals("freekassa", web.provider)
        assertEquals(
            listOf("goai.fk.month", "goai.fk.pass30", "goai.fk.tokens50"),
            web.products.map { it.productId },
        )
        val month = web.products[0]
        assertEquals("month", month.period)
        assertNull(month.durationDays)
        assertTrue(month.isSubscription)
        assertFalse(month.isPass)
        assertFalse(month.androidOnly)
        assertEquals("Premium, 1 month", month.displayName)
        assertEquals(WebPrice(BigDecimal("299"), "RUB"), month.price)
        assertEquals(listOf<ProductEffect>(ProductEffect.SetPremium("premium", null, null)), month.effects)

        val pass = web.products[1]
        assertEquals(WebPrice(BigDecimal("349.5"), "RUB"), pass.price)
        assertNull(pass.period)
        assertEquals(30, pass.durationDays)
        assertTrue(pass.isPass)
        assertEquals(listOf<ProductEffect>(ProductEffect.SetPremium("premium", 30, null)), pass.effects)

        val tokens = web.products[2]
        assertTrue(tokens.androidOnly)
        assertTrue(tokens.isConsumable)
        assertEquals(listOf<ProductEffect>(ProductEffect.GrantCredits(50, null, null, null)), tokens.effects)
    }

    @Test
    fun `webCheckout null clears it`() = runTest {
        val transport = FakeTransport()
        val client = bootstrapped(transport, ServerFixtures.WEB_CHECKOUT_JSON)
        assertNotNull(client.webCheckout.value)
        transport.enqueue(200, bundle("null"))
        client.ensureUser()
        assertNull(client.webCheckout.value)
    }

    @Test
    fun `a bundle without the key keeps the last value`() = runTest {
        val transport = FakeTransport()
        val client = bootstrapped(transport, ServerFixtures.WEB_CHECKOUT_JSON)
        transport.enqueue(200, bundle(null))
        client.ensureUser()
        assertEquals(3, client.webCheckout.value!!.products.size)
    }

    @Test
    fun `restoreUser's webCheckout is parsed`() = runTest {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        transport.enqueue(
            200,
            """
            {
              "token": "jwt-2", "restored": true, "applied": [],
              "user": { "id": "u2", "premium": { "tier": "pro" }, "credits": { "balance": 0 } },
              "webCheckout": ${ServerFixtures.WEB_CHECKOUT_JSON}
            }
            """.trimIndent(),
        )
        client.restorePurchases(receipts = listOf("""{"platform":"google_play"}"""))
        assertEquals(3, client.webCheckout.value!!.products.size)

        transport.enqueue(
            200,
            """{ "token": "jwt-3", "restored": true, "applied": [],
                "user": { "id": "u2", "premium": { "tier": "pro" }, "credits": { "balance": 0 } },
                "webCheckout": null }""",
        )
        client.restorePurchases(receipts = listOf("""{"platform":"google_play"}"""))
        assertNull(client.webCheckout.value)
    }

    @Test
    fun `a product without productId or a numeric price is skipped`() = runTest {
        val json = """
            { "provider": "freekassa", "products": [
              { "type": "consumable", "price": { "amount": 1, "currency": "RUB" } },
              { "productId": "bad.price", "type": "consumable", "price": { "amount": "free", "currency": "RUB" } },
              { "productId": "no.price", "type": "consumable" },
              { "productId": "ok", "type": "consumable", "price": { "amount": 10, "currency": "RUB" }, "effects": [] }
            ] }
        """.trimIndent()
        val client = bootstrapped(FakeTransport(), json)
        assertEquals(listOf("ok"), client.webCheckout.value!!.products.map { it.productId })
    }

    @Test
    fun `provider defaults to freekassa`() = runTest {
        val client = bootstrapped(FakeTransport(), """{ "products": [] }""")
        assertEquals(WebCheckout("freekassa", emptyList()), client.webCheckout.value)
    }

    @Test
    fun `clearUser forgets it`() = runTest {
        val client = bootstrapped(FakeTransport(), ServerFixtures.WEB_CHECKOUT_JSON)
        client.clearUser()
        assertNull(client.webCheckout.value)
    }

    @Test
    fun `a 401 wipe forgets it`() = runTest {
        val transport = FakeTransport()
        val client = bootstrapped(transport, ServerFixtures.WEB_CHECKOUT_JSON)
        transport.enqueue(401, """{ "error": "invalid_user_token" }""")
        runCatching { client.currentSubscription() }
        assertNull(client.webCheckout.value)
    }

    @Test
    fun `SalesStore webCheckout is the client's flow`() = runTest {
        val client = bootstrapped(FakeTransport(), ServerFixtures.WEB_CHECKOUT_JSON)
        val store = SalesStore(client)
        assertSame(client.webCheckout, store.webCheckout)
        assertEquals(3, store.webCheckout.value!!.products.size)
    }
}
