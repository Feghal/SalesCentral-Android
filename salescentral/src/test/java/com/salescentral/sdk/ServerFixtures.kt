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
     * pushes for [code] (each branch's fields; see the line refs).
     */
    fun rejected(code: String, productId: String, token: String, orderId: String = "GPA.3300-0000-0000-00000"): String =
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

    /** The server's per-receipt codes that can never become applicable (Swift's `terminalReceiptErrors`). */
    val TERMINAL_CODES = listOf("expired_transaction", "revoked_transaction", "invalid_transaction", "invalid_receipt")

    /** Every other code `receiptIngest.js` can send, plus one it does not send yet. */
    val RETRYABLE_CODES = listOf(
        "verification_failed", "pending_transaction", "package_name_mismatch", "product_not_registered",
        "production_receipt_on_sandbox_user", "ownership_boundary", "transaction_owner_mismatch",
        "some_future_code",
    )

    /** A createOrFetchUser bundle carrying [PRODUCTS_JSON] (plus [moreProducts], JSON objects). */
    fun bundleWithProducts(vararg moreProducts: String): String {
        val products = PRODUCTS_JSON.trim().removeSuffix("]").trimEnd() +
            moreProducts.joinToString("") { ",\n  $it" } + "\n]"
        return TestFixtures.bundleJson(extras = """, "products": $products""")
    }
}
