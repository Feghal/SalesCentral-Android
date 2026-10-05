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

    /** A createOrFetchUser bundle carrying [PRODUCTS_JSON] (plus [moreProducts], JSON objects). */
    fun bundleWithProducts(vararg moreProducts: String): String {
        val products = PRODUCTS_JSON.trim().removeSuffix("]").trimEnd() +
            moreProducts.joinToString("") { ",\n  $it" } + "\n]"
        return TestFixtures.bundleJson(extras = """, "products": $products""")
    }
}
