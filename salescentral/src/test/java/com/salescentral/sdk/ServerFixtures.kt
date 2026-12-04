package com.salescentral.sdk

/**
 * Wire shapes copied from the SalesCentral SERVER's own output, not
 * hand-written — the 1.4.1 tests' hand-written `"type": "subscription"` (a
 * value the server never sends) is what hid audit B1.
 */
object ServerFixtures {

    /**
     * The bundle's `products` array as the server emits it. Produced by
     * running `serializeProductForSDK` from
     * `central_sales_rest/utils/productSerializer.js` (at 342db6c; the bundle
     * maps every enabled Product through it — `userController.js`
     * `registeredProducts`) over one product of each of the four types
     * `models/Product.js` `PRODUCT_TYPES` allows:
     *
     * ```
     * node -e 'const { serializeProductForSDK } = require("./central_sales_rest/utils/productSerializer");
     *   console.log(JSON.stringify([...four products...].map(serializeProductForSDK), null, 2))'
     * ```
     *
     * (null effect fields are dropped by the serializer, which is why e.g.
     * `durationDays` is absent from the weekly plan's `set_premium`.)
     */
    const val PRODUCTS_JSON = """
[
  {
    "productId": "goai.sub.weekly",
    "type": "auto_renewable_subscription",
    "displayName": "Weekly",
    "description": "",
    "subscriptionPeriod": "P1W",
    "effects": [
      {
        "type": "set_premium",
        "tier": "pro",
        "trialDurationDays": 3
      },
      {
        "type": "grant_credits",
        "amount": 60,
        "trialAmount": 30
      }
    ]
  },
  {
    "productId": "goai.tokens.1",
    "type": "consumable",
    "displayName": "10 tokens",
    "description": "",
    "effects": [
      {
        "type": "grant_credits",
        "amount": 10
      }
    ]
  },
  {
    "productId": "lifetime",
    "type": "non_consumable",
    "displayName": "Lifetime",
    "description": "",
    "effects": [
      {
        "type": "set_premium",
        "tier": "pro"
      }
    ]
  },
  {
    "productId": "pass.month",
    "type": "non_renewing_subscription",
    "displayName": "Month pass",
    "description": "",
    "subscriptionPeriod": "P1M",
    "effects": [
      {
        "type": "set_premium",
        "tier": "pro",
        "durationDays": 30
      }
    ]
  }
]"""

    const val WEEKLY = "goai.sub.weekly"
    const val TOKENS = "goai.tokens.1"
    const val LIFETIME = "lifetime"
    const val PASS = "pass.month"

    // ------------------------------------------------------------------
    // applyPurchases answers (POST /purchases)
    // ------------------------------------------------------------------

    /**
     * The HTTP 200 envelope `purchaseController.js` `exports.apply` answers
     * with: `{ ok: true, applied: [...], user: userView(...) }` — HTTP 200
     * even when the one receipt in it was NOT applied (`applied[0].ok ==
     * false`), which is what audit B2 is about.
     */
    fun applyResponse(vararg applied: String, balance: Int = 100, tier: String = "free"): String = """
        {
          "ok": true,
          "applied": [ ${applied.joinToString(", ")} ],
          "user": { "id": "u1", "premium": { "tier": "$tier" }, "credits": { "balance": $balance } }
        }
    """.trimIndent()

    /**
     * An applied receipt (`receiptIngest.js`, the `ok: true` result). With
     * [acknowledgedByServer], the additive `acknowledged: true` the server's
     * acknowledge backstop adds when it acknowledged the purchase itself
     * (droid T2, `applyVerifiedReceipt`).
     */
    fun appliedOk(
        productId: String,
        token: String,
        orderId: String = "GPA.3300-0000-0000-00000",
        alreadyProcessed: Boolean = false,
        acknowledgedByServer: Boolean = false,
    ): String = """
        { "ok": true, "transactionId": "$orderId", "originalTransactionId": "$token", "productId": "$productId",
          "alreadyProcessed": $alreadyProcessed, "effects": [], "ownerResolutionSource": "app_account_token"
          ${if (acknowledgedByServer) ", \"acknowledged\": true" else ""} }
    """.trimIndent()

    /**
     * A receipt the server did not apply, in the exact shape `receiptIngest.js`
     * pushes for [code] (each branch's fields; see the line refs). [retryable]:
     * the additive flag servers from droid2 N3+ (2026-10) put on every failed
     * result (`withRetryable` in `receiptIngest.js`); null = an older server.
     */
    fun rejected(
        code: String,
        productId: String,
        token: String,
        orderId: String = "GPA.3300-0000-0000-00000",
        retryable: Boolean? = null,
    ): String = rejectedShape(code, productId, token, orderId).let { json ->
        if (retryable == null) json else json.trimEnd().removeSuffix("}").trimEnd() + ", \"retryable\": $retryable }"
    }

    private fun rejectedShape(code: String, productId: String, token: String, orderId: String): String =
        when (code) {
            // :111 — not a receipt string at all.
            "invalid_receipt" -> """{ "ok": false, "error": "invalid_receipt" }"""
            // :124 (a throw while verifying) / :128 (Google said no, or could not be asked).
            "verification_failed" -> """{ "ok": false, "error": "verification_failed", "detail": "subscription_fetch_http_503" }"""
            // :121 — googlePlay.js coded errors.
            "package_name_mismatch", "pending_transaction" -> """{ "ok": false, "error": "$code" }"""
            // :142
            "invalid_transaction" -> """{ "ok": false, "error": "invalid_transaction" }"""
            // :194
            "expired_transaction" ->
                """{ "ok": false, "error": "expired_transaction", "transactionId": "$orderId", "originalTransactionId": "$token", "productId": "$productId", "expiresDate": 1790000000000 }"""
            // :240-245
            "product_not_registered" ->
                """{ "ok": false, "error": "product_not_registered", "productId": "$productId", "message": "Product $productId is not configured for this app" }"""
            // :156-160 (production_receipt_on_sandbox_user), :171 (revoked_transaction),
            // :217-221 (ownership_boundary), :307-313 (transaction_owner_mismatch) — and
            // any code a newer server adds.
            else ->
                """{ "ok": false, "error": "$code", "transactionId": "$orderId", "originalTransactionId": "$token", "productId": "$productId" }"""
        }

    // ------------------------------------------------------------------
    // currentSubscription answers (GET /subscriptions/current)
    // ------------------------------------------------------------------

    /**
     * `purchaseController.js` `currentSubscription` for a Play subscription in
     * grace, in account hold and paused (droid2 N3+): printed by running the
     * controller with Google faked (`tests/helpers/fakeGooglePlay.js`, an RTDN
     * per state), field for field; only the dates are re-based on [now] so the
     * derived flags read them against the test's clock.
     */
    fun currentInGrace(now: java.time.Instant, graceEnd: java.time.Instant = now.plusSeconds(6 * 86_400)): String = """
        {"ok":true,"subscription":{"id":"cf36a988-22c7-4718-a927-76c3cd43e1dd","productId":"goai.sub.weekly","status":"billing_retry",
        "expiresAt":"${now.minusSeconds(3_600)}","isAutoRenewing":true,"isInTrial":false,"trialEndsAt":null,"environment":"Production",
        "billingIssueDetectedAt":"$now","gracePeriodExpiresAt":"$graceEnd","isInBillingRetry":true},
        "premium":{"tier":"pro","expiresAt":"$graceEnd","source":"subscription","isTrial":false,"trialEndsAt":null,
        "billingIssueDetectedAt":"$now","gracePeriodExpiresAt":"$graceEnd","status":"grace"}}
    """.trimIndent()

    /**
     * A FreeKassa row of `currentSubscription`, as `currentSubscription`
     * (`controllers/purchaseController.js`) assembles it: the row common to
     * every platform (`id`, `platform: "freekassa"`, `isInTrial` false,
     * `environment`, `billingIssueDetectedAt`, `isInBillingRetry`, then the
     * plain `expiresAt` / `gracePeriodExpiresAt`) overridden by the spread of
     * `subscriptionView` (`utils/freekassaAccessView.js`): `productId`,
     * `displayName`, `status`, `isAutoRenewing`, `expiresAt`, `nextChargeAt`,
     * `gracePeriodExpiresAt`, `price { amount, currency }`, `failedAttempts`.
     * No `trialEndsAt`: an unset Mongo field is dropped by `res.json`. A null
     * date is an explicit JSON null (`iso(null)`). `status`:
     *  - `active`: renewing, one failed attempt less than a retry (0), next charge at the period end;
     *  - `cancelled`: not renewing, access until `expiresAt`; `nextChargeAt` is still the period end, because
     *    cancelling writes only `status` and `isAutoRenewing` (`cancelSet`) and never clears it;
     *  - `billing_retry`: renewing, 1 failed attempt, a grace end, a billing issue open.
     */
    fun currentFreeKassa(now: java.time.Instant, status: String = "billing_retry"): String {
        val retry = status == "billing_retry"
        val expires = if (retry) now.minusSeconds(3_600) else now.plusSeconds(10 * 86_400)
        val grace = if (retry) "\"${now.plusSeconds(2 * 86_400)}\"" else "null"
        val nextCharge = when (status) {
            "active", "cancelled" -> "\"$expires\""
            "billing_retry" -> "\"${now.plusSeconds(86_400)}\""
            else -> "null"
        }
        val issue = if (retry) "\"$now\"" else "null"
        return """
            {"ok":true,"subscription":{"id":"7c1b0e52-3a4d-4f0e-9a55-0f3d2a9d6b11","platform":"freekassa",
            "productId":"goai.web.month","status":"$status","expiresAt":"$expires","isAutoRenewing":${status != "cancelled"},
            "isInTrial":false,"environment":"Production",
            "billingIssueDetectedAt":$issue,"gracePeriodExpiresAt":$grace,"isInBillingRetry":${retry},
            "displayName":"Premium (month)","nextChargeAt":$nextCharge,
            "price":{"amount":299,"currency":"RUB"},"failedAttempts":${if (retry) 1 else 0}},
            "premium":{"tier":"pro","expiresAt":${if (retry) grace else "\"$expires\""},"source":"subscription","isTrial":false,"trialEndsAt":null,
            "billingIssueDetectedAt":$issue,"gracePeriodExpiresAt":$grace,"status":"${if (retry) "grace" else status}"}}
        """.trimIndent()
    }

    /** See [currentInGrace]: account hold — `billing_retry`, no grace end, no access. */
    fun currentOnHold(now: java.time.Instant): String = """
        {"ok":true,"subscription":{"id":"60ead18a-62ab-4d47-8295-42cb262cdc1b","productId":"goai.sub.weekly","status":"billing_retry",
        "expiresAt":"${now.minusSeconds(3_600)}","isAutoRenewing":true,"isInTrial":false,"trialEndsAt":null,"environment":"Production",
        "billingIssueDetectedAt":"$now","gracePeriodExpiresAt":null,"isInBillingRetry":true},
        "premium":{"tier":"free","expiresAt":null,"source":"expired","isTrial":false,"trialEndsAt":null,
        "billingIssueDetectedAt":"$now","gracePeriodExpiresAt":null,"status":"billing_retry"}}
    """.trimIndent()

    /** See [currentInGrace]: paused — no `subscription`, the additive `pausedSubscription`. */
    fun currentPaused(now: java.time.Instant, resumeAt: java.time.Instant = now.plusSeconds(7 * 86_400)): String = """
        {"ok":true,"subscription":null,"premium":{"tier":"free","expiresAt":null,"source":"expired","isTrial":false,"trialEndsAt":null,
        "billingIssueDetectedAt":null,"gracePeriodExpiresAt":null,"status":"expired"},
        "pausedSubscription":{"id":"eb02b97e-9d38-4c1b-82e3-72068f544d64","productId":"goai.sub.weekly","status":"expired",
        "expiresAt":"${now.minusSeconds(60)}","autoResumeAt":"$resumeAt","isAutoRenewing":true,"environment":"Production"}}
    """.trimIndent()

    /** The server's per-receipt codes that can never become applicable (Swift's `terminalReceiptErrors`). */
    val TERMINAL_CODES = listOf("expired_transaction", "revoked_transaction", "invalid_transaction", "invalid_receipt")

    /** Every other code `receiptIngest.js` can send, plus one it does not send yet. */
    val RETRYABLE_CODES = listOf(
        "verification_failed", "pending_transaction", "package_name_mismatch", "product_not_registered",
        "production_receipt_on_sandbox_user", "ownership_boundary", "transaction_owner_mismatch",
        "some_future_code",
    )

    /**
     * The bundle's `webCheckout` as the server emits it: the object returned by
     * `webCheckoutFor` in `central_sales_rest/utils/freekassaAccess.js`, whose
     * `products` come from `webCatalog` / `toWebProduct` over three enabled
     * `provider: 'freekassa'` products (a month subscription, a 30-day pass, a
     * 50-token consumable). Each entry is `serializeProductForSDK`'s output
     * (`productId`, `type`, `displayName`, `description`, `effects`; no
     * `subscriptionPeriod` because FreeKassa products carry none) plus `price`
     * (`providerPrice`, currency defaulting to RUB), `period` (`freekassaPeriod`
     * or null), `durationDays` (the `set_premium` effect's, or null) and
     * `androidOnly` (`type === 'consumable'`). A null `period` / `durationDays`
     * is sent as an explicit JSON null, not dropped.
     */
    const val WEB_CHECKOUT_JSON = """
{
  "provider": "freekassa",
  "products": [
    {
      "productId": "goai.fk.month",
      "type": "auto_renewable_subscription",
      "displayName": "Premium, 1 month",
      "description": "Auto-renewing monthly access",
      "effects": [ { "type": "set_premium", "tier": "premium" } ],
      "price": { "amount": 299, "currency": "RUB" },
      "period": "month",
      "durationDays": null,
      "androidOnly": false
    },
    {
      "productId": "goai.fk.pass30",
      "type": "non_renewing_subscription",
      "displayName": "Premium, 30 days",
      "description": "30 days of access, paid once",
      "effects": [ { "type": "set_premium", "tier": "premium", "durationDays": 30 } ],
      "price": { "amount": 349.5, "currency": "RUB" },
      "period": null,
      "durationDays": 30,
      "androidOnly": false
    },
    {
      "productId": "goai.fk.tokens50",
      "type": "consumable",
      "displayName": "50 tokens",
      "description": "A pack of 50 tokens",
      "effects": [ { "type": "grant_credits", "amount": 50 } ],
      "price": { "amount": 99, "currency": "RUB" },
      "period": null,
      "durationDays": null,
      "androidOnly": true
    }
  ]
}
"""

    /** A createOrFetchUser bundle carrying [PRODUCTS_JSON] (plus [moreProducts], JSON objects). */
    fun bundleWithProducts(vararg moreProducts: String): String {
        val products = PRODUCTS_JSON.trim().removeSuffix("]").trimEnd() +
            moreProducts.joinToString("") { ",\n  $it" } + "\n]"
        return TestFixtures.bundleJson(extras = """, "products": $products""")
    }
}
