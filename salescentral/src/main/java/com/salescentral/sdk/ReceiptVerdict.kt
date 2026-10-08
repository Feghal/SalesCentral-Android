package com.salescentral.sdk

/**
 * What the server's per-receipt answer to an upload means for the Google Play
 * purchase behind it (audit B2).
 *
 * The server answers HTTP 200 for every upload it could process, and reports
 * each receipt in `applied[]` — `ok: false` with a machine code when it did
 * NOT apply it (`central_sales_rest/utils/receiptIngest.js`). Only an applied
 * receipt may be acknowledged or consumed: Play refunds a purchase nobody
 * acknowledged within 3 days, and that refund is the user's protection when
 * the server never granted anything. Acknowledging (or consuming a token
 * pack) after a rejection took the money and delivered nothing.
 *
 * Mirrors the Swift SDK's `SalesClient.terminalReceiptErrors` /
 * `shouldFinish(after:)` (`sdk/swift/Sources/SalesCentral/SalesClient.swift`),
 * adapted to Play: on iOS a terminal rejection is finished so StoreKit stops
 * replaying it; on Play it is left unacknowledged so Google refunds it.
 */
internal enum class ReceiptVerdict {

    /** `ok: true`: the server applied the receipt — finish (acknowledge / consume) it with Play. */
    APPLIED,

    /**
     * Rejected for a reason the purchase itself carries — lapsed, refunded,
     * structurally unusable — so no retry can ever apply it. Left unfinished
     * (Google refunds it), not retried, reported.
     */
    TERMINAL,

    /**
     * Not applied yet, for a reason a later upload can fix: a Google API,
     * permission or clock problem on the server (`verification_failed` —
     * unless the server says `retryable: false`: Google does not know the token), a
     * product the operator has not registered yet, a Play purchase still
     * settling (`pending_transaction`), a package name the operator can
     * correct, or an identity / ownership question a later upload on the right
     * identity answers. Left unfinished and retried within Play's 3-day
     * window. Also any code this SDK does not know, and an answer with no
     * per-receipt result at all: only an explicit `ok: true` finishes a purchase.
     */
    RETRY,
    ;

    companion object {

        /**
         * The server's per-receipt codes that can never become applicable —
         * the same set as the Swift SDK's `terminalReceiptErrors`:
         * - `expired_transaction` — the subscription period already ended;
         * - `revoked_transaction` — Google cancelled / refunded the purchase;
         * - `invalid_transaction` — no product id or purchase token in it;
         * - `invalid_receipt` — not a receipt at all.
         */
        val TERMINAL_ERRORS: Set<String> = setOf(
            "expired_transaction",
            "revoked_transaction",
            "invalid_transaction",
            "invalid_receipt",
        )

        /** The reason recorded when the server's answer carried no per-receipt result. */
        const val NO_RECEIPT_RESULT = "no_receipt_result"

        /**
         * Since 1.6.3 the server's own `retryable` flag decides when it sends
         * one (servers from 2026-10): `false` for a purchase no later upload
         * can apply — including a token Google does not know, which
         * `verification_failed` used to share with transient failures — and
         * `true` for one a later upload can. Without the flag (an older
         * server) the code decides, as before.
         */
        fun of(applied: AppliedReceipt?): ReceiptVerdict = when {
            applied == null -> RETRY
            applied.ok -> APPLIED
            applied.retryable == false -> TERMINAL
            applied.retryable == true -> RETRY
            applied.error in TERMINAL_ERRORS -> TERMINAL
            else -> RETRY
        }
    }
}
