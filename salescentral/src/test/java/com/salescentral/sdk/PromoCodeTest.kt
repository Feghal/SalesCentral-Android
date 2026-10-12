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
 * Promo codes (SDK 1.7.0): [SalesClient.redeemPromoCode] / [SalesStore.redeemPromoCode] against the
 * server's `redeemPromoCode` token endpoint — `200 { ok: true, redemption, user }`,
 * `200 { ok: false, error, retryAfterSeconds?, redemption? }`.
 */
class PromoCodeTest {

    private val userJson = """
        { "id": "u1", "premium": { "tier": "pro", "expiresAt": "2026-11-11T10:00:00.000Z", "source": "promo" },
          "credits": { "balance": 150, "locked": 0 } }
    """.trimIndent()

    @Test
    fun `the parity table normalises like the server`() {
        // The same pairs the server (utils/promoCodes.normaliseCode, tests/promoCodes.test.js) and the
        // Swift SDK assert. Non-ASCII inputs are written as escapes so no editor can change them.
        val table = listOf(
            "launch50" to "LAUNCH50",
            "  abcde-fghjk " to "ABCDEFGHJK",
            "ab_cd ef" to "ABCDEF",
            "ＬＡＵＮＣＨ５０" to "LAUNCH50", // full-width -> ASCII (NFKC)
            "LAUNCH​50" to "LAUNCH50", // zero-width space dropped
            "ЛАУНЧ" to "", // Cyrillic never becomes Latin
            "LАUNCH50" to "LUNCH50", // a Cyrillic A inside is dropped, so it can't match LAUNCH50
            "goai://redeem?code=abc" to "GOAIREDEEMCODEABC",
            "straße" to "STRASSE",
        )
        for ((input, want) in table) assertEquals(input, want, normalisePromoCode(input))
        assertEquals(128, normalisePromoCode("a".repeat(500)).length)
    }

    @Test
    fun `the raw input is cut to 128 characters before normalising`() {
        // 128 spaces then a code: the server cuts the RAW input first, so the code is never reached.
        assertEquals("", normalisePromoCode(" ".repeat(128) + "LAUNCH50"))
        assertEquals("LAUNCH50", normalisePromoCode(" ".repeat(120) + "LAUNCH50"))
    }

    @Test
    fun `redeemed - posts the normalised code to the token and replaces the cached user`() = runTest {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        transport.enqueue(200, TestFixtures.bundleJson(balance = 50))
        client.ensureUser()
        transport.enqueue(
            200,
            """{ "ok": true, "redemption": { "id": "r1", "code": "LAUNCH50", "campaign": "launch", "credits": 100,
                 "premium": { "tier": "pro", "expiresAt": "2026-11-11T10:00:00.000Z" }, "premiumSkipped": null,
                 "redeemedAt": "2026-10-12T10:00:00.000Z" }, "user": $userJson }""",
        )
        val result = client.redeemPromoCode("  launch-50 ")

        val sent = transport.requests.last()
        assertTrue(sent.url.endsWith("/666666666666"))
        assertEquals("POST", sent.method)
        assertEquals("LAUNCH50", JSONObject(sent.body!!).getString("code"))
        assertEquals("jwt-1", sent.headers["x-user-token"])
        // An asserted endpoint (mirrors the server's `assert: true`): with no attest service the SDK
        // says so explicitly instead of sending nothing.
        assertEquals("1", sent.headers["x-attest-unsupported"])
        result as PromoRedemptionResult.Redeemed
        assertEquals("r1", result.redemption.id)
        assertEquals(100, result.redemption.credits)
        assertEquals("launch", result.redemption.campaign)
        assertEquals(Instant.parse("2026-11-11T10:00:00Z"), result.redemption.premium?.expiresAt)
        assertEquals("pro", result.redemption.premium?.tier)
        assertFalse(result.redemption.premium!!.isLifetime)
        assertNull(result.redemption.premiumSkipped)
        assertEquals(Instant.parse("2026-10-12T10:00:00Z"), result.redemption.redeemedAt)
        assertEquals(150, result.user?.credits?.balance)
        assertEquals(150, client.currentUser?.credits?.balance)
        assertEquals("promo", client.currentUser?.premium?.source)
    }

    @Test
    fun `lifetime and skipped premium parse`() = runTest {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()
        transport.enqueue(
            200,
            """{ "ok": true, "redemption": { "id": "r2", "code": "X", "credits": 0,
            "premium": { "tier": "pro", "expiresAt": null } }, "user": $userJson }""",
        )
        val life = client.redeemPromoCode("X1234") as PromoRedemptionResult.Redeemed
        assertTrue(life.redemption.premium!!.isLifetime)
        assertNull(life.redemption.premiumSkipped)
        assertNull(life.redemption.campaign)
        assertNull(life.redemption.redeemedAt)

        transport.enqueue(
            200,
            """{ "ok": true, "redemption": { "id": "r3", "code": "Y", "credits": 20,
            "premium": null, "premiumSkipped": "subscriber" }, "user": $userJson }""",
        )
        val skipped = client.redeemPromoCode("Y1234") as PromoRedemptionResult.Redeemed
        assertEquals(PromoPremiumSkip.SUBSCRIBER, skipped.redemption.premiumSkipped)
        assertNull(skipped.redemption.premium)

        transport.enqueue(
            200,
            """{ "ok": true, "redemption": { "id": "r4", "code": "Z", "credits": 5,
            "premium": null, "premiumSkipped": "lifetime" }, "user": $userJson }""",
        )
        val lifetimeSkip = client.redeemPromoCode("Z1234") as PromoRedemptionResult.Redeemed
        assertEquals(PromoPremiumSkip.LIFETIME, lifetimeSkip.redemption.premiumSkipped)
    }

    @Test
    fun `a redemption answer without its redemption is a decoding error`() = runTest {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()
        transport.enqueue(200, """{ "ok": true, "user": $userJson }""")
        try {
            client.redeemPromoCode("CODE1234")
            fail("expected Decoding")
        } catch (e: SalesError.Decoding) {
            assertTrue(e.message!!.contains("redemption"))
        }
    }

    @Test
    fun `every rejection maps, unknown codes keep their raw reason, the user is untouched`() = runTest {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        transport.enqueue(200, TestFixtures.bundleJson(balance = 7))
        client.ensureUser()
        val table = mapOf(
            "invalid_code" to PromoRejectReason.INVALID_CODE,
            "code_not_started" to PromoRejectReason.NOT_STARTED,
            "code_expired" to PromoRejectReason.EXPIRED,
            "code_used_up" to PromoRejectReason.USED_UP,
            "already_redeemed" to PromoRejectReason.ALREADY_REDEEMED,
            "already_redeemed_batch" to PromoRejectReason.ALREADY_REDEEMED_BATCH,
            "already_premium" to PromoRejectReason.ALREADY_PREMIUM,
            "too_many_attempts" to PromoRejectReason.TOO_MANY_ATTEMPTS,
            "not_eligible" to PromoRejectReason.NOT_ELIGIBLE,
            "brand_new_reason" to PromoRejectReason.UNKNOWN,
        )
        for ((wire, reason) in table) {
            transport.enqueue(200, """{ "ok": false, "error": "$wire" }""")
            val r = client.redeemPromoCode("CODE1234") as PromoRedemptionResult.Rejected
            assertEquals(wire, reason, r.reason)
            assertEquals(wire, r.rawReason)
            assertNull(wire, r.retryAfterSeconds)
            assertNull(wire, r.previous)
        }
        assertEquals(7, client.currentUser?.credits?.balance)
        transport.enqueue(200, """{ "ok": false, "error": "too_many_attempts", "retryAfterSeconds": 720 }""")
        assertEquals(720L, (client.redeemPromoCode("CODE1234") as PromoRedemptionResult.Rejected).retryAfterSeconds)
        transport.enqueue(
            200,
            """{ "ok": false, "error": "already_redeemed", "redemption": { "id": "r1", "code": "CODE1234",
            "credits": 5, "redeemedAt": "2026-10-03T08:00:00.000Z" } }""",
        )
        val again = client.redeemPromoCode("CODE1234") as PromoRedemptionResult.Rejected
        assertEquals(Instant.parse("2026-10-03T08:00:00Z"), again.previous?.redeemedAt)
        assertEquals(5, again.previous?.credits)
        assertEquals(7, client.currentUser?.credits?.balance)
    }

    @Test
    fun `a missing token is a descriptive InvalidState and availability says so`() = runTest {
        val transport = FakeTransport()
        val config = SalesConfig(
            baseUrl = "https://sales.example.com",
            apiKey = "csk_test",
            tokens = TestFixtures.tokens.copy(redeemPromoCode = null),
            tokenStore = InMemoryTokenStore(),
        )
        val client = SalesClient(config, transport)
        assertFalse(client.isPromoCodeRedemptionAvailable)
        try {
            client.redeemPromoCode("LAUNCH50")
            fail("expected InvalidState")
        } catch (e: SalesError.InvalidState) {
            assertTrue(e.message!!.contains("redeemPromoCode token not configured"))
        }
        assertTrue("no request left the client", transport.requests.isEmpty())
        assertTrue(TestFixtures.client(FakeTransport()).isPromoCodeRedemptionAvailable)
    }

    @Test
    fun `availability is false when the server runs the platform analytics-only`() = runTest {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport)
        assertTrue(client.isPromoCodeRedemptionAvailable)
        transport.enqueue(200, TestFixtures.bundleJson(extras = """, "analyticsOnly": true"""))
        client.ensureUser()
        assertFalse(client.isPromoCodeRedemptionAvailable)
    }

    @Test
    fun `the store replaces its user on a redemption and leaves it on a rejection`() = runTest {
        val transport = FakeTransport()
        val store = SalesStore(TestFixtures.client(transport))
        assertTrue(store.isPromoCodeRedemptionAvailable)
        transport.enqueue(200, TestFixtures.bundleJson(balance = 1))
        transport.enqueue(200, """{ "subscription": null, "premium": { "tier": "free" } }""")
        store.bootstrap(UserContext())
        assertEquals(1, store.user.value?.credits?.balance)

        transport.enqueue(200, """{ "ok": false, "error": "code_expired" }""")
        val rejected = store.redeemPromoCode("OLDCODE1")
        assertTrue(rejected is PromoRedemptionResult.Rejected)
        assertEquals(1, store.user.value?.credits?.balance)

        transport.enqueue(
            200,
            """{ "ok": true, "redemption": { "id": "r9", "code": "NEW1", "credits": 149 }, "user": $userJson }""",
        )
        store.redeemPromoCode("NEW12345")
        assertEquals(150, store.user.value?.credits?.balance)
        assertEquals("promo", store.user.value?.premium?.source)
    }
}
