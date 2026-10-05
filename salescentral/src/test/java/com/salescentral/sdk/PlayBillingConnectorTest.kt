package com.salescentral.sdk

import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.Purchase
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlayBillingConnector] driven end to end through [FakePlayStore] (Play) and
 * [FakeTransport] (the SalesCentral server).
 */
class PlayBillingConnectorTest {

    private val weekly = "goai.sub.weekly"

    private fun connector(transport: FakeTransport = FakeTransport()): Pair<PlayBillingConnector, FakePlayStore> {
        val play = FakePlayStore()
        return PlayBillingConnector(play, TestFixtures.client(transport)) to play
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

    @Test
    fun `a dismissed sheet is UserCancelled and uploads nothing`() = runTest {
        val transport = FakeTransport()
        val (connector, play) = connector(transport)

        val result = connector.purchaseFlow(weekly) {
            play.deliver(BillingResponseCode.USER_CANCELED)
            FakePlayStore.result(BillingResponseCode.OK)
        }

        assertEquals(PurchaseResult.UserCancelled, result)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `a sheet Play refuses to open is InvalidState with Play's code`() = runTest {
        val (connector, _) = connector()

        val thrown = runCatching {
            connector.purchaseFlow(weekly) { FakePlayStore.result(BillingResponseCode.BILLING_UNAVAILABLE, "unavailable") }
        }.exceptionOrNull()

        assertTrue(thrown is SalesError.InvalidState)
        assertEquals("Invalid state: billing_error_3: unavailable", thrown?.message)
    }

    @Test
    fun `a pending purchase is Pending and is not uploaded yet`() = runTest {
        val transport = FakeTransport()
        val (connector, play) = connector(transport)

        val result = connector.purchaseFlow(weekly) {
            play.deliver(BillingResponseCode.OK, listOf(FakePlayStore.purchase(weekly, "tok-1", state = 4)))
            FakePlayStore.result(BillingResponseCode.OK)
        }

        assertEquals(PurchaseResult.Pending, result)
        assertTrue("nothing to upload until Play says PURCHASED", transport.requests.isEmpty())
        assertTrue(play.acknowledgeCalls().isEmpty())
    }
}
