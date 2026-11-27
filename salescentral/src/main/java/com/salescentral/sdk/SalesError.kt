package com.salescentral.sdk

/**
 * Errors surfaced by [SalesClient].
 *
 * The [Http] case carries the server's machine-readable `error` code so
 * callers can branch on specific failure modes (e.g. `insufficient_credits`
 * for a paywall). The human-readable `message` is best-effort.
 */
sealed class SalesError(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** The request reached the server but returned a non-2xx response. */
    class Http(val status: Int, val errorCode: String, val serverMessage: String?) :
        SalesError("HTTP $status $errorCode" + (serverMessage?.let { ": $it" } ?: ""))

    /** The response couldn't be decoded into the expected shape. */
    class Decoding(detail: String) : SalesError("Decoding error: $detail")

    /**
     * The transport itself failed (DNS, TLS, offline, etc.) — or, since the
     * device attestation rides on every asserted call, Play Integrity could
     * not produce a token (the message reads `play_integrity: <NAME> (<code>)`
     * and [integrityErrorCode] is set) — or Google Play Billing refused a call
     * ([billingResponseCode] is set).
     */
    class Network @JvmOverloads constructor(
        detail: String,
        /**
         * Set when this was Play Integrity failing to produce a token (public
         * since 1.4.3): Google's `IntegrityErrorCode` — e.g. `-3`
         * NETWORK_ERROR, `-8` TOO_MANY_REQUESTS, `-14`
         * PLAY_STORE_VERSION_OUTDATED, `-15` PLAY_SERVICES_VERSION_OUTDATED
         * (developer.android.com/google/play/integrity/error-codes) — or `0`
         * when it failed without a code of its own (no answer within 25 s, an
         * unexpected error). Null for a transport failure. Lets an app tell
         * "update the Play Store" from "you're offline".
         */
        val integrityErrorCode: Int? = null,
        /**
         * Set when Google Play Billing refused the call (since 1.8.0): its
         * `BillingClient.BillingResponseCode` — the connection
         * (`startConnection`), a product query (`loadProducts`) or a purchase
         * query. E.g. `3` BILLING_UNAVAILABLE (Google's first cause: an
         * out-of-date Play Store; also an unsupported country, no Google
         * account), `-2` FEATURE_NOT_SUPPORTED (this device's Play Store cannot
         * serve the call — `queryProductDetailsAsync` on a Play too old for it,
         * with no fallback since Billing 8), `2` SERVICE_UNAVAILABLE, `-1`
         * SERVICE_DISCONNECTED; `-3` SERVICE_TIMEOUT also for a call or
         * connection Play never answered. Null for anything else. Lets an app
         * tell Play refusing from "you're offline" — and `-2` ("update the
         * Play Store") from `3` (that, or a country or account Play cannot
         * bill: not by itself a reason to ask for an update); the same code is
         * still at the end of the message, `(<code>)`.
         */
        val billingResponseCode: Int? = null,
    ) : SalesError("Network error: $detail")

    /** A precondition wasn't met locally (e.g. no token, invalid input). */
    class InvalidState(detail: String) : SalesError("Invalid state: $detail")

    /**
     * Hardware attestation is unavailable on this device. The client doesn't
     * throw this from its request path — unattested platforms run as SANDBOX
     * identities instead (mirroring the iOS Simulator). Retained for API
     * stability and for direct misuse of the attest plumbing.
     */
    class AttestUnsupported : SalesError("Device attestation unsupported on this device")

    /**
     * Google Play completed the purchase of [productId] but the backend has
     * not applied it: the receipt upload failed ([cause]: the [Network] /
     * [Http] / [Decoding] the upload threw, with a non-`SalesError` wrapped
     * as [Network]), or — 1.4.2 — the server answered but did not apply the
     * receipt for a reason a later upload can fix ([cause]: a
     * [ReceiptNotApplied] carrying the server's code, e.g.
     * `verification_failed`, `product_not_registered`). Thrown by
     * [SalesCentral.purchase] in place of the raw failure because the money
     * state is specific and unlike any other purchase error: the user IS
     * charged, the server has NOT applied the purchase, and the SDK left it
     * unacknowledged and re-uploads it while the app runs (1.4.2): on every
     * return to the foreground once its backoff has passed (30 s, then 2 min,
     * 10 min, 30 min, 1 h, then every 2 h), as soon as the network returns
     * after a network failure, on a timer while the process lives, and at the
     * next launch — and at once when the app re-buys the same product
     * (`ITEM_ALREADY_OWNED` re-applies it). The retry state survives process
     * death. The server is idempotent on transaction id, so a retry cannot
     * double-apply. Retries stop when Play's 3-day acknowledgement window has
     * passed: Play then refunds the still-unacknowledged purchase, so nothing
     * is silently kept. [code] and [isClientError] read through to [cause].
     *
     * One precision: `finishPurchase` is also reached through
     * `applyOwnedPurchase` (an `ITEM_ALREADY_OWNED` re-buy), where the
     * purchase may already be acknowledged and uploaded. On that path nothing
     * new was charged, and the retry loop leaves an acknowledged purchase
     * alone (only a consumable is still consumed) — the entitlement is what
     * bootstrap / restore reflect instead. The error class is the same; only
     * the "you are charged and it will be re-uploaded" reading is specific to
     * a fresh purchase.
     */
    class ReceiptUpload(val productId: String, override val cause: SalesError) :
        SalesError("Receipt upload failed for $productId: ${cause.message}", cause)

    /**
     * The server answered a receipt upload but did not apply the receipt
     * (`applied[0].ok == false`) for a reason a later upload can fix —
     * [reason] is the server's per-receipt code: `verification_failed` (the
     * server could not verify it with Google right now: an API, permission or
     * clock problem), `product_not_registered`, `pending_transaction`,
     * `package_name_mismatch`, `production_receipt_on_sandbox_user`,
     * `ownership_boundary`, `transaction_owner_mismatch`, a code this SDK
     * does not know, or `no_receipt_result` when the answer carried none.
     *
     * Only ever seen as a [ReceiptUpload]'s [ReceiptUpload.cause] (1.4.2):
     * the purchase stays unacknowledged and the SDK re-uploads it, and `code`
     * reads through to [reason]. A rejection that can never apply
     * (`expired_transaction`, `revoked_transaction`, `invalid_transaction`,
     * `invalid_receipt`) is not this error: `purchase()` returns
     * [PurchaseResult.NotEntitled] for those.
     */
    class ReceiptNotApplied(val reason: String) : SalesError("Receipt not applied: $reason")

    /**
     * The server's `error` code if this is an HTTP error, otherwise null.
     * Handy for `when (err.code) { … }` paywall / restore flows. A
     * [ReceiptUpload] answers with its [ReceiptUpload.cause]'s code, a
     * [ReceiptNotApplied] with the server's per-receipt [ReceiptNotApplied.reason].
     */
    val code: String?
        get() = when (this) {
            is Http -> errorCode
            is ReceiptUpload -> cause.code
            is ReceiptNotApplied -> reason
            else -> null
        }

    /** True for HTTP 4xx (through a [ReceiptUpload]'s cause too), false otherwise. */
    val isClientError: Boolean
        get() = when (this) {
            is Http -> status in 400..499
            is ReceiptUpload -> cause.isClientError
            else -> false
        }
}
