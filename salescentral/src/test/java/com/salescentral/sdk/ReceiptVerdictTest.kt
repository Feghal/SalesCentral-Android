package com.salescentral.sdk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 1.6.3: the server's additive `retryable` flag on a failed per-receipt result
 * (droid2 N3+, `receiptIngest.js` `withRetryable`) decides whether an upload is
 * worth repeating. `verification_failed` used to mean both "Google does not know
 * this purchase token" (never) and "Google could not be asked" (later); only the
 * server can tell them apart. Without the flag (an older server) the code
 * decides, as before.
 */
class ReceiptVerdictTest {

    private fun verdict(json: String) = ReceiptVerdict.of(AppliedReceipt.fromJson(JSONObject(json)))
    private fun rejected(code: String, retryable: Boolean? = null) =
        verdict(ServerFixtures.rejected(code, ServerFixtures.WEEKLY, "tok", retryable = retryable))

    @Test
    fun `the flag is parsed, and absent on older servers`() {
        assertEquals(false, AppliedReceipt.fromJson(JSONObject(ServerFixtures.rejected("verification_failed", "p", "t", retryable = false))).retryable)
        assertEquals(true, AppliedReceipt.fromJson(JSONObject(ServerFixtures.rejected("verification_failed", "p", "t", retryable = true))).retryable)
        assertNull(AppliedReceipt.fromJson(JSONObject(ServerFixtures.rejected("verification_failed", "p", "t"))).retryable)
        assertNull(AppliedReceipt.fromJson(JSONObject(ServerFixtures.appliedOk("p", "t"))).retryable)
    }

    @Test
    fun `retryable false is final whatever the code`() {
        assertEquals("Google does not know the token", ReceiptVerdict.TERMINAL, rejected("verification_failed", retryable = false))
        for (code in ServerFixtures.RETRYABLE_CODES + ServerFixtures.TERMINAL_CODES) {
            assertEquals(code, ReceiptVerdict.TERMINAL, rejected(code, retryable = false))
        }
    }

    @Test
    fun `retryable true is retried whatever the code`() {
        for (code in ServerFixtures.RETRYABLE_CODES + ServerFixtures.TERMINAL_CODES) {
            assertEquals(code, ReceiptVerdict.RETRY, rejected(code, retryable = true))
        }
    }

    @Test
    fun `without the flag the code decides, as before`() {
        for (code in ServerFixtures.RETRYABLE_CODES) assertEquals(code, ReceiptVerdict.RETRY, rejected(code))
        for (code in ServerFixtures.TERMINAL_CODES) assertEquals(code, ReceiptVerdict.TERMINAL, rejected(code))
    }

    @Test
    fun `only ok true is applied, and no result at all is retried`() {
        assertEquals(ReceiptVerdict.APPLIED, verdict(ServerFixtures.appliedOk("p", "t")))
        assertEquals(
            "a stray flag on an applied result changes nothing",
            ReceiptVerdict.APPLIED,
            verdict("""{ "ok": true, "productId": "p", "retryable": false }"""),
        )
        assertEquals(ReceiptVerdict.RETRY, ReceiptVerdict.of(null))
    }
}
