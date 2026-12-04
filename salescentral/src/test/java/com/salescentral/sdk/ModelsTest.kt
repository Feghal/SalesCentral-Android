package com.salescentral.sdk

import com.android.billingclient.api.BillingClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ModelsTest {

    @Test
    fun `user parses with tolerant defaults for lean responses`() {
        val user = SalesUser.fromJson(
            JSONObject(
                """
                { "id": "u1", "premium": { "tier": "free" }, "credits": { "balance": 5 } }
                """,
            ),
        )
        assertEquals("u1", user.id)
        assertEquals(5, user.credits.balance)
        assertEquals(0, user.credits.locked)
        assertTrue(user.entitlements.isEmpty())
        assertTrue(user.features.isEmpty())
        assertTrue(user.properties.isEmpty())
        assertNull(user.stats)
        assertFalse(user.isPaid)
    }

    @Test
    fun `user parses full payload`() {
        val user = SalesUser.fromJson(
            JSONObject(
                """
                {
                  "id": "u2",
                  "premium": { "tier": "pro", "expiresAt": "2999-01-01T00:00:00.000Z", "isTrial": true },
                  "credits": { "balance": 10, "locked": 90, "nextUnlockAt": "2999-01-01T00:00:00Z" },
                  "entitlements": { "pro_pack": { "active": true } },
                  "features": ["export"],
                  "properties": { "name": "Alice", "orders": 3, "vip": true },
                  "stats": { "sessionCount": 7 }
                }
                """,
            ),
        )
        assertTrue(user.isPaid)
        assertTrue(user.isInTrial)
        assertEquals(90, user.credits.locked)
        assertEquals(true, user.entitlements["pro_pack"]?.active)
        assertEquals(listOf("export"), user.features)
        assertEquals(SalesPropertyValue.StringValue("Alice"), user.properties["name"])
        assertEquals(SalesPropertyValue.NumberValue(3.0), user.properties["orders"])
        assertEquals(SalesPropertyValue.BoolValue(true), user.properties["vip"])
        assertEquals(7, user.stats?.sessionCount)
    }

    // Mirrors PremiumExpiryTests.swift — expiry is respected locally.

    @Test
    fun `expired premium reports free`() {
        val premium = PremiumState(tier = "pro", expiresAt = Instant.now().minusSeconds(60))
        assertFalse(premium.isPaid)
        assertEquals("free", premium.effectiveTier)
    }

    @Test
    fun `active premium reports paid and lapsed trial reports not in trial`() {
        val active = PremiumState(tier = "pro", expiresAt = Instant.now().plusSeconds(3600))
        assertTrue(active.isPaid)
        assertEquals("pro", active.effectiveTier)

        val lifetime = PremiumState(tier = "pro", expiresAt = null)
        assertTrue(lifetime.isPaid)

        val lapsedTrial = PremiumState(
            tier = "pro",
            expiresAt = Instant.now().plusSeconds(3600),
            isTrial = true,
            trialEndsAt = Instant.now().minusSeconds(60),
        )
        assertFalse(lapsedTrial.isInTrial)
    }

    @Test
    fun `dates parse with and without fractional seconds`() {
        assertEquals(
            Instant.parse("2026-06-11T08:15:30.123Z"),
            JsonUtil.parseDate("2026-06-11T08:15:30.123Z"),
        )
        assertEquals(
            Instant.parse("2026-06-11T08:15:30Z"),
            JsonUtil.parseDate("2026-06-11T08:15:30Z"),
        )
        assertEquals(
            Instant.parse("2026-06-11T06:15:30Z"),
            JsonUtil.parseDate("2026-06-11T08:15:30+02:00"),
        )
        assertNull(JsonUtil.parseDate("not-a-date"))
        assertNull(JsonUtil.parseDate(null))
    }

    @Test
    fun `retention claim result reads flat credits`() {
        val result = RetentionClaimResult.fromJson(
            JSONObject(
                """
                {
                  "granted": { "amount": 25, "bonus": 100, "total": 125, "streakDay": 7 },
                  "retention": { "enabled": true, "available": false, "reason": "already_claimed" },
                  "balance": 350,
                  "locked": 0
                }
                """,
            ),
        )
        assertEquals(125, result.granted.total)
        assertEquals(7, result.granted.streakDay)
        assertEquals(350, result.credits.balance)
        assertEquals(false, result.retention?.available)
    }

    @Test
    fun `apply result parses applied receipts and user`() {
        val result = ApplyResult.fromJson(
            JSONObject(
                """
                {
                  "applied": [
                    { "ok": true, "transactionId": "t1", "productId": "p1" },
                    { "ok": false, "error": "expired_transaction" }
                  ],
                  "user": { "id": "u1", "premium": { "tier": "pro" }, "credits": { "balance": 0 } }
                }
                """,
            ),
        )
        assertEquals(2, result.applied.size)
        assertTrue(result.applied[0].ok)
        assertEquals("expired_transaction", result.applied[1].error)
        assertEquals("u1", result.user?.id)
        assertEquals("absent: the SDK acknowledges itself", null, result.applied[0].acknowledged)
    }

    // ---- 1.6.3: grace, account hold and pause, explicit ----------------------------

    private val now: Instant = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS) // the server sends milliseconds
    private fun current(json: String) = CurrentSubscriptionResponse.fromJson(JSONObject(json))

    @Test
    fun `a FreeKassa row parses the web fields`() {
        val s = current(ServerFixtures.currentFreeKassa(now, "billing_retry")).subscription!!
        assertEquals("freekassa", s.platform)
        assertTrue(s.isWeb)
        assertEquals("goai.web.month", s.productId)
        assertEquals("Premium (month)", s.displayName)
        assertEquals("billing_retry", s.status)
        assertTrue(s.isAutoRenewing)
        assertEquals(now.minusSeconds(3_600), s.expiresAt)
        assertEquals(now.plusSeconds(86_400), s.nextChargeAt)
        assertEquals(now.plusSeconds(2 * 86_400), s.gracePeriodExpiresAt)
        assertEquals(WebPrice(java.math.BigDecimal("299"), "RUB"), s.price)
        assertEquals(1, s.failedAttempts)
        assertTrue(s.isInGracePeriod)
    }

    @Test
    fun `a cancelled FreeKassa row keeps its next charge, which cancelling never clears`() {
        val s = current(ServerFixtures.currentFreeKassa(now, "cancelled")).subscription!!
        assertTrue(s.isWeb)
        assertFalse(s.isAutoRenewing)
        assertEquals("the period end, though nothing will be charged", s.expiresAt, s.nextChargeAt)
        assertNull(s.gracePeriodExpiresAt)
        assertEquals(0, s.failedAttempts)
        assertFalse(s.isInGracePeriod)
    }

    @Test
    fun `a Play row is not web, and a row from an older server has no platform`() {
        val play = current(ServerFixtures.currentInGrace(now).replace("\"productId\"", "\"platform\":\"google_play\",\"productId\"")).subscription!!
        assertEquals("google_play", play.platform)
        assertFalse(play.isWeb)
        assertNull(play.price)
        assertNull(play.displayName)
        assertNull(play.failedAttempts)

        val old = current(ServerFixtures.currentInGrace(now)).subscription!!
        assertNull(old.platform)
        assertFalse(old.isWeb)
        assertTrue(old.isInGracePeriod)
        assertFalse(old.isOnHold)
    }

    @Test
    fun `a subscription in its grace period says so`() {
        val r = current(ServerFixtures.currentInGrace(now))
        val s = r.subscription!!
        assertEquals("billing_retry", s.status)
        assertTrue(s.isInGracePeriod)
        assertFalse(s.isOnHold)
        assertFalse(s.isPaused)
        assertEquals(true, s.isInBillingRetry)
        assertEquals(Instant.parse(JSONObject(ServerFixtures.currentInGrace(now)).getJSONObject("subscription").getString("gracePeriodExpiresAt")), s.gracePeriodExpiresAt)
        assertNotNull(s.billingIssueDetectedAt)
        assertNull(r.pausedSubscription)
        assertTrue("access continues", r.premium.isPaid)
    }

    @Test
    fun `account hold says so - no access, the same billing_retry status`() {
        val r = current(ServerFixtures.currentOnHold(now))
        val s = r.subscription!!
        assertEquals("billing_retry", s.status)
        assertTrue(s.isOnHold)
        assertFalse(s.isInGracePeriod)
        assertFalse(s.isPaused)
        assertNull(s.gracePeriodExpiresAt)
        assertFalse(r.premium.isPaid)
    }

    @Test
    fun `a grace end that passed reads as hold until the server reads Google again`() {
        val s = current(ServerFixtures.currentInGrace(now, graceEnd = now.minusSeconds(60))).subscription!!
        assertFalse(s.isInGracePeriod)
        assertTrue(s.isOnHold)
    }

    @Test
    fun `Apple's billing retry after grace - expired, still retrying - reads as hold`() {
        val s = SubscriptionDetail.fromJson(
            JSONObject(
                """{ "id": "s", "productId": "p", "status": "expired", "isAutoRenewing": true, "environment": "Production",
                   "billingIssueDetectedAt": "${now.minusSeconds(86_400)}", "gracePeriodExpiresAt": null, "isInBillingRetry": true }""",
            ),
        )
        assertTrue(s.isOnHold)
        assertFalse(s.isInGracePeriod)
        val over = SubscriptionDetail.fromJson(JSONObject("""{ "id": "s", "productId": "p", "status": "expired", "isInBillingRetry": false }"""))
        assertFalse("expired for good", over.isOnHold)
    }

    @Test
    fun `a paused subscription rides along as pausedSubscription`() {
        val r = current(ServerFixtures.currentPaused(now))
        assertNull("still no `subscription`, as older SDKs saw it", r.subscription)
        val p = r.pausedSubscription!!
        assertTrue(p.isPaused)
        assertFalse(p.isOnHold)
        assertFalse(p.isInGracePeriod)
        assertEquals("goai.sub.weekly", p.productId)
        assertEquals(Instant.parse(JSONObject(ServerFixtures.currentPaused(now)).getJSONObject("pausedSubscription").getString("autoResumeAt")), p.autoResumeAt)
        assertFalse(r.premium.isPaid)
    }

    @Test
    fun `live subscriptions and older servers' answers set none of them`() {
        for (status in listOf("active", "cancelled", "expired", "billing_retry")) {
            val s = SubscriptionDetail.fromJson(JSONObject("""{ "id": "s", "productId": "p", "status": "$status", "isAutoRenewing": true, "environment": "Production" }"""))
            assertNull(s.isInBillingRetry)
            assertNull(s.gracePeriodExpiresAt)
            assertNull(s.autoResumeAt)
            assertFalse(status, s.isInGracePeriod)
            assertFalse(status, s.isPaused)
            assertEquals("an older server's billing_retry row is still a failed renewal without a grace end", status == "billing_retry", s.isOnHold)
        }
        assertNull(current("""{ "ok": true, "subscription": null, "premium": { "tier": "free" } }""").pausedSubscription)
    }

    @Test
    fun `an applied receipt says when the server acknowledged it`() {
        val applied = AppliedReceipt.fromJson(JSONObject(ServerFixtures.appliedOk("p", "t", acknowledgedByServer = true)))
        assertEquals(true, applied.acknowledged)
    }
}

// Mirrors ProductEffectTests.swift.
class ProductEffectTest {

    @Test
    fun `effects parse each known type`() {
        val product = SalesProduct.fromJson(
            JSONObject(
                """
                {
                  "productId": "com.foo.pro",
                  "type": "auto_renewable_subscription",
                  "displayName": "Pro",
                  "effects": [
                    { "type": "set_premium", "tier": "pro", "durationDays": 30 },
                    { "type": "grant_credits", "amount": 500, "unlockAmount": 100, "unlockPeriod": "day" },
                    { "type": "grant_entitlement", "entitlement": "cloud_sync" },
                    { "type": "unlock_feature", "feature": "export" },
                    { "type": "something_new", "foo": 1 }
                  ]
                }
                """,
            ),
        )
        assertEquals(5, product.effects.size)
        assertEquals(
            ProductEffect.SetPremium(tier = "pro", durationDays = 30, trialDurationDays = null),
            product.effects[0],
        )
        assertEquals(
            ProductEffect.GrantCredits(amount = 500, trialAmount = null, unlockAmount = 100, unlockPeriod = "day"),
            product.effects[1],
        )
        assertEquals(
            ProductEffect.GrantEntitlement(entitlement = "cloud_sync", durationDays = null, trialDurationDays = null),
            product.effects[2],
        )
        assertEquals(ProductEffect.UnlockFeature(feature = "export"), product.effects[3])
        assertEquals(ProductEffect.Unknown(type = "something_new"), product.effects[4])
        assertTrue(product.isSubscription)
        assertFalse(product.isConsumable)
    }

    @Test
    fun `paywall parses data as any values`() {
        val pw = SalesPaywall.fromJson(
            JSONObject(
                """
                {
                  "key": "main",
                  "name": "Main paywall",
                  "productIds": ["a", "b"],
                  "data": { "cta": "Buy now", "discount": 20, "ratio": 0.5, "on": true, "list": [1, "x"] }
                }
                """,
            ),
        )
        assertEquals(listOf("a", "b"), pw.productIds)
        assertEquals("Buy now", pw.data["cta"]?.stringValue)
        assertEquals(20, pw.data["discount"]?.intValue)
        assertEquals(0.5, pw.data["ratio"]?.doubleValue)
        assertEquals(true, pw.data["on"]?.boolValue)
        assertEquals(2, pw.data["list"]?.arrayValue?.size)
    }
}

/**
 * SDK 1.4.2 (audit B1): the server's product types, read from the server's
 * own serializer output ([ServerFixtures.PRODUCTS_JSON]). Before 1.4.2
 * `isSubscription` was `type == "subscription"`, a value the server never
 * sends, so every subscription was queried from Play as an in-app product
 * and none could be listed or sold.
 */
class ProductTypeTest {

    private val products: Map<String, SalesProduct> = JSONArray(ServerFixtures.PRODUCTS_JSON).let { arr ->
        (0 until arr.length()).map { SalesProduct.fromJson(arr.getJSONObject(it)) }
    }.associateBy { it.productId }

    private fun product(type: String) = SalesProduct.fromJson(JSONObject().put("productId", "p").put("type", type))

    @Test
    fun `the server's auto-renewable subscription is a Play subscription`() {
        val weekly = products.getValue(ServerFixtures.WEEKLY)
        assertEquals("auto_renewable_subscription", weekly.type)
        assertTrue(weekly.isSubscription)
        assertFalse(weekly.isConsumable)
        assertEquals(BillingClient.ProductType.SUBS, weekly.playProductType)
        assertFalse("a subscription is acknowledged, never consumed", weekly.isConsumedOnPlay)
    }

    @Test
    fun `the three one-time types are Play in-app products`() {
        for (id in listOf(ServerFixtures.TOKENS, ServerFixtures.LIFETIME, ServerFixtures.PASS)) {
            val p = products.getValue(id)
            assertFalse("$id (${p.type})", p.isSubscription)
            assertEquals("$id (${p.type})", BillingClient.ProductType.INAPP, p.playProductType)
        }
    }

    @Test
    fun `consumables and non-renewing passes are consumed, a non-consumable is acknowledged`() {
        val tokens = products.getValue(ServerFixtures.TOKENS)
        assertTrue(tokens.isConsumable)
        assertTrue(tokens.isConsumedOnPlay)
        // A pass must be buyable again once it runs out; Play only allows that for a consumed purchase.
        val pass = products.getValue(ServerFixtures.PASS)
        assertFalse("not the admin's consumable type", pass.isConsumable)
        assertTrue(pass.isConsumedOnPlay)
        val lifetime = products.getValue(ServerFixtures.LIFETIME)
        assertFalse(lifetime.isConsumable)
        assertFalse(lifetime.isConsumedOnPlay)
    }

    @Test
    fun `the legacy subscription type still reads as a subscription`() {
        val legacy = product("subscription")
        assertTrue(legacy.isSubscription)
        assertEquals(BillingClient.ProductType.SUBS, legacy.playProductType)
    }

    @Test
    fun `an unknown type has no Play product type`() {
        val future = product("something_new")
        assertFalse(future.isSubscription)
        assertFalse(future.isConsumable)
        assertEquals(null, future.playProductType)
        assertFalse(future.isConsumedOnPlay)
    }
}
