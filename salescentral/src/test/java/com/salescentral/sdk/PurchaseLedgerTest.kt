package com.salescentral.sdk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The purchase ledger's on-disk shape (what survives process death). */
class PurchaseLedgerTest {

    @Test
    fun `a record survives the round trip through its stored JSON`() {
        val record = PurchaseRecord(
            productId = "goai.sub.weekly",
            state = PurchaseRecord.State.NOT_APPLIED,
            firstSeenAtMs = 1_790_000_000_000,
            failures = 3,
            retryAtMs = 1_790_000_600_000,
            lastError = "verification_failed",
            waitsForNetwork = true,
        )

        assertEquals(record, PurchaseRecord.fromJson(JSONObject(record.toJson().toString())))
    }

    @Test
    fun `a rejection the server called final survives the round trip (1_6_3)`() {
        val record = PurchaseRecord(
            productId = "goai.tokens.1",
            state = PurchaseRecord.State.GIVEN_UP,
            firstSeenAtMs = 1_790_000_000_000,
            lastError = "verification_failed",
            terminal = true,
        )
        val stored = record.toJson()
        assertEquals(true, stored.getBoolean("terminal"))
        assertEquals(record, PurchaseRecord.fromJson(JSONObject(stored.toString())))
        assertTrue(record.isRejectedForGood)
    }

    @Test
    fun `a record from 1_6_2 or older reads as not final, and its code decides`() {
        val old = PurchaseRecord.fromJson(JSONObject("""{ "productId": "p", "state": "GIVEN_UP", "firstSeenAtMs": 1, "lastError": "verification_failed" }"""))
        assertEquals(false, old?.terminal)
        assertFalse("given up because Play's window passed: not a rejection", old!!.isRejectedForGood)
        val expired = PurchaseRecord.fromJson(JSONObject("""{ "productId": "p", "state": "GIVEN_UP", "firstSeenAtMs": 1, "lastError": "expired_transaction" }"""))
        assertTrue(expired!!.isRejectedForGood)
        val pending = PurchaseRecord("p", PurchaseRecord.State.NOT_APPLIED, firstSeenAtMs = 1, lastError = "expired_transaction")
        assertFalse("only a given-up record is rejected for good", pending.isRejectedForGood)
    }

    @Test
    fun `an unreadable record is treated as absent`() {
        assertNull(PurchaseRecord.fromJson(JSONObject("""{ "productId": "p", "state": "FROM_A_NEWER_SDK", "firstSeenAtMs": 1 }""")))
        assertNull(PurchaseRecord.fromJson(JSONObject("""{ "state": "APPLIED" }""")))
    }

    @Test
    fun `records are filed under a hash of the purchase token, never the token`() {
        val token = "opaque-play-purchase-token.AO-J1Oz"
        val key = PurchaseLedger.key(token)

        assertEquals(64, key.length)
        assertTrue(key.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(key.contains(token))
        assertEquals(key, PurchaseLedger.key(token))
    }

    @Test
    fun `only not-applied and applied records are waiting for another attempt`() {
        fun state(s: PurchaseRecord.State) = PurchaseRecord("p", s, firstSeenAtMs = 0).isPending
        assertTrue(state(PurchaseRecord.State.NOT_APPLIED))
        assertTrue(state(PurchaseRecord.State.APPLIED))
        assertFalse(state(PurchaseRecord.State.GIVEN_UP))
        assertFalse(state(PurchaseRecord.State.FINISHED))
    }
}
