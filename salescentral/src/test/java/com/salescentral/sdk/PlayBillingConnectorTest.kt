package com.salescentral.sdk

import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlayBillingConnector] driven end to end through [FakePlayStore] (Play) and
 * [FakeTransport] (the SalesCentral server).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayBillingConnectorTest {

    private val weekly = ServerFixtures.WEEKLY
    private val tokens = ServerFixtures.TOKENS

    /** Run [block] with a fresh [BillingTestRig], closed afterwards. */
    private fun rigTest(block: suspend TestScope.(BillingTestRig) -> Unit) = runTest {
        val rig = BillingTestRig(this)
        try {
            block(rig)
        } finally {
            rig.close()
        }
    }

    @Test
    fun `the fake builds Play purchases the way the library reads them`() {
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        assertEquals(Purchase.PurchaseState.PURCHASED, bought.purchaseState)
        assertEquals(listOf(weekly), bought.products)
        assertEquals("tok-1", bought.purchaseToken)
        assertFalse(bought.isAcknowledged)
        assertTrue(bought.isAutoRenewing)
        assertEquals("u1", bought.accountIdentifiers?.obfuscatedAccountId)
        assertEquals(Purchase.PurchaseState.PENDING, FakePlayStore.purchase(weekly, "tok-2", state = 4).purchaseState)
    }

    // ------------------------------------------------------------------
    // Products: the Play query type comes from the server's product type (B1)
    // ------------------------------------------------------------------

    @Test
    fun `loadProducts asks Play for the subscription as SUBS and the one-time products as INAPP`() = rigTest { rig ->
        rig.bootstrap()

        rig.connector.loadProducts(listOf(weekly, tokens, ServerFixtures.LIFETIME, ServerFixtures.PASS))

        assertEquals(
            listOf(
                BillingClient.ProductType.SUBS to listOf(weekly),
                BillingClient.ProductType.INAPP to listOf(tokens, ServerFixtures.LIFETIME, ServerFixtures.PASS),
            ),
            rig.play.productQueries,
        )
    }

    @Test
    fun `a product query Play refuses is a Network error carrying Play's code`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.productQueryCode = BillingResponseCode.FEATURE_NOT_SUPPORTED

        val thrown = runCatching { rig.connector.loadProducts(listOf(weekly)) }.exceptionOrNull()

        assertTrue("$thrown", thrown is SalesError.Network)
        thrown as SalesError.Network
        assertEquals(BillingResponseCode.FEATURE_NOT_SUPPORTED, thrown.billingResponseCode)
        assertEquals(null, thrown.integrityErrorCode)
        assertTrue("the code is still in the message", thrown.message!!.endsWith("(${BillingResponseCode.FEATURE_NOT_SUPPORTED})"))
    }

    @Test
    fun `a product of a type the SDK does not know is asked for as both`() = rigTest { rig ->
        rig.bootstrap("""{ "productId": "x.future", "type": "something_new", "effects": [] }""")

        rig.connector.loadProducts(listOf(weekly, "x.future", tokens))

        assertEquals(
            listOf(
                BillingClient.ProductType.SUBS to listOf(weekly, "x.future"),
                BillingClient.ProductType.INAPP to listOf("x.future", tokens),
            ),
            rig.play.productQueries,
        )
    }

    // ------------------------------------------------------------------
    // The purchase sheet
    // ------------------------------------------------------------------

    @Test
    fun `a dismissed sheet is UserCancelled and uploads nothing`() = rigTest { rig ->

        val result = rig.connector.purchaseFlow(weekly) {
            rig.play.deliver(BillingResponseCode.USER_CANCELED)
            FakePlayStore.result(BillingResponseCode.OK)
        }

        assertEquals(PurchaseResult.UserCancelled, result)
        assertTrue(rig.transport.requests.isEmpty())
    }

    @Test
    fun `a sheet Play refuses to open is InvalidState with Play's code`() = rigTest { rig ->

        val thrown = runCatching {
            rig.connector.purchaseFlow(weekly) { FakePlayStore.result(BillingResponseCode.BILLING_UNAVAILABLE, "unavailable") }
        }.exceptionOrNull()

        assertTrue(thrown is SalesError.InvalidState)
        assertEquals("Invalid state: billing_error_3: unavailable", thrown?.message)
    }

    @Test
    fun `a pending purchase is Pending and is not uploaded yet`() = rigTest { rig ->

        val result = rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", state = 4))

        assertEquals(PurchaseResult.Pending, result)
        assertTrue("nothing to upload until Play says PURCHASED", rig.transport.requests.isEmpty())
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
    }

    // ------------------------------------------------------------------
    // B2: only a receipt the server APPLIED is acknowledged / consumed
    // ------------------------------------------------------------------

    @Test
    fun `an applied subscription is acknowledged and reported as Success`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.appliedOk(weekly, "tok-1"), tier = "pro"))

        val result = rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))

        assertTrue(result is PurchaseResult.Success)
        assertEquals(listOf("acknowledge:tok-1"), rig.play.acknowledgeCalls())
        assertTrue(rig.play.consumeCalls().isEmpty())
        assertEquals("one upload", 1, rig.uploads().size)
    }

    @Test
    fun `an applied token pack is consumed, not acknowledged`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.appliedOk(tokens, "tok-1"), balance = 110))

        val result = rig.buy(tokens, FakePlayStore.purchase(tokens, "tok-1"))

        assertTrue(result is PurchaseResult.Success)
        assertEquals(listOf("consume:tok-1"), rig.play.consumeCalls())
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
    }

    @Test
    fun `a subscription the server already acknowledged is not acknowledged again`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(
            200,
            ServerFixtures.applyResponse(ServerFixtures.appliedOk(weekly, "tok-1", acknowledgedByServer = true), tier = "pro"),
        )

        val result = rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))

        assertTrue(result is PurchaseResult.Success)
        assertTrue("the server's acknowledge stands", rig.play.acknowledgeCalls().isEmpty())
        assertEquals(PurchaseRecord.State.FINISHED, rig.ledger.get(PurchaseLedger.key("tok-1"))?.state)
    }

    @Test
    fun `a token pack the server acknowledged is still consumed`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(
            200,
            ServerFixtures.applyResponse(ServerFixtures.appliedOk(tokens, "tok-1", acknowledgedByServer = true)),
        )

        rig.buy(tokens, FakePlayStore.purchase(tokens, "tok-1"))

        assertEquals("acknowledged is not consumed: the pack could not be bought again", listOf("consume:tok-1"), rig.play.consumeCalls())
    }

    @Test
    fun `a transient rejection leaves the purchase unacknowledged and throws ReceiptUpload`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("verification_failed", weekly, "tok-1")))

        val thrown = runCatching { rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)) }.exceptionOrNull()

        val upload = thrown as SalesError.ReceiptUpload
        assertEquals(weekly, upload.productId)
        assertTrue(upload.cause is SalesError.ReceiptNotApplied)
        assertEquals("verification_failed", upload.code)
        assertTrue("never acknowledged: Google's 3-day refund stays the user's protection", rig.play.acknowledgeCalls().isEmpty())
    }

    @Test
    fun `an unregistered token pack is never consumed`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("product_not_registered", tokens, "tok-1")))

        val thrown = runCatching { rig.buy(tokens, FakePlayStore.purchase(tokens, "tok-1")) }.exceptionOrNull()

        assertEquals("product_not_registered", (thrown as SalesError.ReceiptUpload).code)
        assertTrue("a consumed pack can never be re-delivered", rig.play.consumeCalls().isEmpty())
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
    }

    @Test
    fun `every retryable rejection leaves the purchase unfinished and throws ReceiptUpload`() = runTest {
        for (code in ServerFixtures.RETRYABLE_CODES) {
            val rig = BillingTestRig(this)
            rig.bootstrap()
            rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected(code, tokens, "tok-$code")))

            val thrown = runCatching { rig.buy(tokens, FakePlayStore.purchase(tokens, "tok-$code")) }.exceptionOrNull()

            assertTrue("$code: $thrown", thrown is SalesError.ReceiptUpload)
            assertEquals(code, (thrown as SalesError.ReceiptUpload).code)
            assertTrue("$code: not consumed", rig.play.consumeCalls().isEmpty())
            assertTrue("$code: not acknowledged", rig.play.acknowledgeCalls().isEmpty())
            rig.close()
        }
    }

    @Test
    fun `every terminal rejection leaves the purchase unfinished and is NotEntitled`() = runTest {
        for (code in ServerFixtures.TERMINAL_CODES) {
            val rig = BillingTestRig(this)
            rig.bootstrap()
            rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected(code, weekly, "tok-$code")))

            val result = rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-$code", autoRenewing = true))

            assertEquals(code, PurchaseResult.NotEntitled(code), result)
            assertTrue("$code: not acknowledged, so Google refunds it", rig.play.acknowledgeCalls().isEmpty())
            assertTrue("$code: not consumed", rig.play.consumeCalls().isEmpty())
            rig.close()
        }
    }

    @Test
    fun `a token Google does not know is NotEntitled and left for Google to refund (1_6_3)`() = rigTest { rig ->
        // The server says `retryable: false` (droid2 N3+): Google answered 404 for
        // the token. Retrying could never apply it; Google's 3-day refund is the
        // user's protection.
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("verification_failed", weekly, "tok-1", retryable = false)))

        val result = rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true))

        assertEquals(PurchaseResult.NotEntitled("verification_failed"), result)
        assertTrue("not acknowledged, so Google refunds it", rig.play.acknowledgeCalls().isEmpty())
        assertTrue(rig.play.consumeCalls().isEmpty())
    }

    @Test
    fun `a transient verification failure the server calls retryable still throws ReceiptUpload`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("verification_failed", tokens, "tok-1", retryable = true)))

        val thrown = runCatching { rig.buy(tokens, FakePlayStore.purchase(tokens, "tok-1")) }.exceptionOrNull()

        assertEquals("verification_failed", (thrown as SalesError.ReceiptUpload).code)
        assertTrue(rig.play.consumeCalls().isEmpty())
    }

    @Test
    fun `an answer with no per-receipt result is not taken as applied`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse())

        val thrown = runCatching { rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)) }.exceptionOrNull()

        assertTrue(thrown is SalesError.ReceiptUpload)
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
    }

    @Test
    fun `a failed upload leaves the purchase unacknowledged and throws ReceiptUpload with the cause`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(503, """{ "ok": false, "error": "upstream_unavailable" }""")

        val thrown = runCatching { rig.buy(weekly, FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)) }.exceptionOrNull()

        val upload = thrown as SalesError.ReceiptUpload
        assertTrue(upload.cause is SalesError.Http)
        assertEquals("upstream_unavailable", upload.code)
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
    }

    @Test
    fun `an out-of-band purchase the server rejects is not acknowledged`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("verification_failed", weekly, "tok-9")))

        // No purchase() in flight: a pending purchase resolving, a purchase from another surface.
        rig.play.deliver(BillingResponseCode.OK, listOf(FakePlayStore.purchase(weekly, "tok-9", autoRenewing = true)))
        runCurrent()

        assertEquals("uploaded", 1, rig.uploads().size)
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
        assertEquals(0, rig.observedApplied)
    }

    @Test
    fun `an out-of-band purchase the server applies is acknowledged`() = rigTest { rig ->
        rig.bootstrap()
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.appliedOk(weekly, "tok-9"), tier = "pro"))

        rig.play.deliver(BillingResponseCode.OK, listOf(FakePlayStore.purchase(weekly, "tok-9", autoRenewing = true)))
        runCurrent()

        assertEquals(listOf("acknowledge:tok-9"), rig.play.acknowledgeCalls())
        assertEquals(1, rig.observedApplied)
    }

    @Test
    fun `the launch sweep finishes only what the server applied`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(BillingClient.ProductType.INAPP, FakePlayStore.purchase(tokens, "tok-a"))
        rig.play.own(BillingClient.ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-b", autoRenewing = true))
        // Sweep order is INAPP, then SUBS.
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("product_not_registered", tokens, "tok-a")))
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.appliedOk(weekly, "tok-b"), tier = "pro"))

        rig.connector.startObserving()
        runCurrent()

        assertEquals(2, rig.uploads().size)
        assertTrue("the rejected pack is not consumed", rig.play.consumeCalls().isEmpty())
        assertEquals(listOf("acknowledge:tok-b"), rig.play.acknowledgeCalls())
    }
}
