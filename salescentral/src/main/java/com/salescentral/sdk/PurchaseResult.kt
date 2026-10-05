package com.salescentral.sdk

/** Outcome of [SalesCentral.purchase]. */
sealed class PurchaseResult {

    /**
     * Receipt accepted by your backend; effects (premium, credits,
     * entitlements, feature unlocks) have been applied to the user.
     * [applied] is the per-receipt summary if you want to inspect what
     * changed.
     *
     * [alreadyApplied] (1.4.3): true when Play answered "already owned" — so
     * nothing was charged — and the purchase had already been applied before
     * this call (an earlier upload, or the SDK's own retry loop, granted it;
     * this call only finished it with Play). Nothing new was charged or
     * granted: **don't count it as a sale**. False whenever this call's own
     * purchase charged the user, even if the retry loop happened to apply it
     * first; false too when an already-owned purchase is applied for the
     * first time now (its earlier upload had failed).
     */
    data class Success @JvmOverloads constructor(
        val applied: List<AppliedReceipt>,
        val alreadyApplied: Boolean = false,
    ) : PurchaseResult()

    /** User dismissed the Google Play purchase dialog. Not an error. */
    object UserCancelled : PurchaseResult()

    /**
     * The purchase is pending (e.g. Google Play's "pending transactions" —
     * cash payment at a store, parental approval). The purchase observer
     * started by [SalesCentral.start] will upload the receipt automatically
     * once Google resolves it; you can show a "pending approval" hint in
     * the meantime.
     */
    object Pending : PurchaseResult()

    /**
     * Google Play returned a purchase in an unspecified/unverifiable state.
     * Rare; signals tampering or a corrupted Play response — **do not
     * unlock the purchase**.
     */
    data class Unverified(val reason: String) : PurchaseResult()

    /**
     * Google Play returned a purchase (sometimes with no purchase sheet — an
     * already-owned product, an already-active subscription, or a re-test)
     * but it does NOT grant a current entitlement. [reason] is the machine
     * code:
     *  - `expired_transaction`, `revoked_transaction`, `invalid_transaction`,
     *    `invalid_receipt`: the backend rejected the purchase for a reason
     *    that can never change. Money (1.4.2): the SDK leaves it
     *    unacknowledged and does not retry it, so if Play charged for it,
     *    Google refunds it automatically within 3 days and revokes it.
     *    (Before 1.4.2 it was acknowledged first, which cancelled that refund.)
     *  - `already_owned_purchase_not_found`: Play answered "already owned"
     *    but its purchase list holds no purchase of the product — nothing was
     *    charged and nothing was uploaded (Google names a stale Play cache as
     *    a cause; a later attempt may succeed).
     *
     * **Do not unlock**; show your paywall / "subscription expired" state. A
     * rejection a later upload can fix — `product_not_registered`,
     * `verification_failed`, … — is not this case: `purchase()` throws
     * [SalesError.ReceiptUpload] for it.
     */
    data class NotEntitled(val reason: String) : PurchaseResult()

    /** Convenience: was the purchase fully completed (effects applied)? */
    val didSucceed: Boolean get() = this is Success
}
