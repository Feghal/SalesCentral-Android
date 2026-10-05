package com.salescentral.sdk

import com.android.billingclient.api.BillingClient
import org.json.JSONObject

/**
 * A single effect a product applies on purchase, as configured in the admin.
 * Mirrors the server's `Product.effects` entries. [Unknown] keeps the SDK
 * forward-compatible with effect types added on the server later.
 */
sealed class ProductEffect {
    data class SetPremium(
        val tier: String?,
        val durationDays: Int?,
        val trialDurationDays: Int?,
    ) : ProductEffect()

    data class GrantCredits(
        val amount: Int,
        val trialAmount: Int?,
        val unlockAmount: Int?,
        val unlockPeriod: String?,
    ) : ProductEffect()

    data class GrantEntitlement(
        val entitlement: String,
        val durationDays: Int?,
        val trialDurationDays: Int?,
    ) : ProductEffect()

    data class UnlockFeature(val feature: String) : ProductEffect()

    data class Unknown(val type: String) : ProductEffect()

    companion object {
        internal fun fromJson(o: JSONObject): ProductEffect =
            when (val type = o.optString("type", "")) {
                "set_premium" -> SetPremium(
                    tier = JsonUtil.optString(o, "tier"),
                    durationDays = JsonUtil.optInt(o, "durationDays"),
                    trialDurationDays = JsonUtil.optInt(o, "trialDurationDays"),
                )
                "grant_credits" -> GrantCredits(
                    amount = JsonUtil.optInt(o, "amount") ?: 0,
                    trialAmount = JsonUtil.optInt(o, "trialAmount"),
                    unlockAmount = JsonUtil.optInt(o, "unlockAmount"),
                    unlockPeriod = JsonUtil.optString(o, "unlockPeriod"),
                )
                "grant_entitlement" -> GrantEntitlement(
                    entitlement = JsonUtil.optString(o, "entitlement") ?: "",
                    durationDays = JsonUtil.optInt(o, "durationDays"),
                    trialDurationDays = JsonUtil.optInt(o, "trialDurationDays"),
                )
                "unlock_feature" -> UnlockFeature(feature = JsonUtil.optString(o, "feature") ?: "")
                else -> Unknown(type = type)
            }
    }
}

/**
 * A product in the app's catalog, including the effects it grants. Display
 * title/price still come from Google Play (fetched by [productId]); this
 * carries what the product DOES so paywalls can render benefits pre-purchase.
 */
data class SalesProduct(
    val productId: String,
    val type: String,
    val displayName: String = "",
    val description: String = "",
    val subscriptionPeriod: String? = null,
    val effects: List<ProductEffect> = emptyList(),
) {
    /**
     * True when the admin registered this SKU as an auto-renewing subscription
     * (`auto_renewable_subscription`, the server's type — see [TYPE_AUTO_RENEWABLE_SUBSCRIPTION];
     * the legacy `"subscription"` is still accepted). Before 1.4.2 only the
     * legacy value counted, which the server never sends.
     */
    val isSubscription: Boolean
        get() = type == TYPE_AUTO_RENEWABLE_SUBSCRIPTION || type == TYPE_LEGACY_SUBSCRIPTION

    /** True when the admin registered this SKU as a consumable (repurchasable). */
    val isConsumable: Boolean get() = type == TYPE_CONSUMABLE

    /**
     * The Google Play product type to ask Play for: `subs` for a subscription,
     * `inapp` for the three one-time types (Play has no non-renewing
     * subscription; such a pass is a one-time product there), null for a type
     * this SDK does not know — the connector then asks Play under both.
     */
    internal val playProductType: String?
        get() = when (type) {
            TYPE_AUTO_RENEWABLE_SUBSCRIPTION, TYPE_LEGACY_SUBSCRIPTION -> BillingClient.ProductType.SUBS
            TYPE_CONSUMABLE, TYPE_NON_CONSUMABLE, TYPE_NON_RENEWING_SUBSCRIPTION -> BillingClient.ProductType.INAPP
            else -> null
        }

    /**
     * How the SDK finishes this product's purchase with Play once the server
     * applied it: consumed (true) or acknowledged (false). Consumables are
     * consumed so they can be bought again; so is a non-renewing
     * subscription — a pass the user buys again when it runs out, which Play
     * only allows once the earlier purchase is consumed (Apple sells these
     * repeatedly; acknowledging would let a user buy one exactly once per
     * Google account). The server keeps the pass's time on the user record.
     * Everything else — subscriptions, non-consumables, unknown types — is
     * acknowledged, which keeps it owned and restorable.
     */
    internal val isConsumedOnPlay: Boolean
        get() = type == TYPE_CONSUMABLE || type == TYPE_NON_RENEWING_SUBSCRIPTION

    companion object {
        /**
         * The product types the SalesCentral server sends
         * (`central_sales_rest/models/Product.js` `PRODUCT_TYPES`; the admin API
         * rejects any other value).
         */
        const val TYPE_AUTO_RENEWABLE_SUBSCRIPTION = "auto_renewable_subscription"
        const val TYPE_CONSUMABLE = "consumable"
        const val TYPE_NON_CONSUMABLE = "non_consumable"
        const val TYPE_NON_RENEWING_SUBSCRIPTION = "non_renewing_subscription"

        /** What SDK ≤ 1.4.1 expected for a subscription; still read as one. */
        internal const val TYPE_LEGACY_SUBSCRIPTION = "subscription"

        internal fun fromJson(o: JSONObject): SalesProduct = SalesProduct(
            productId = o.optString("productId", ""),
            type = o.optString("type", ""),
            displayName = o.optString("displayName", ""),
            description = o.optString("description", ""),
            subscriptionPeriod = JsonUtil.optString(o, "subscriptionPeriod"),
            effects = o.optJSONArray("effects")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { ProductEffect.fromJson(it) }
                }
            } ?: emptyList(),
        )
    }
}
