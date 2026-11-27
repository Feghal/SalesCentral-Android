package com.salescentral.sdk

import android.app.Activity
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The purchase sheet end to end (audit I6): what reaches Play when a product
 * is bought, every `PurchasesUpdatedListener` outcome, and "already owned" —
 * the path GO AI's one-subscription guard relies on: buying a product Play
 * already holds charges nothing, and the SDK uploads the purchase Play has
 * and acknowledges it (since 1.4.2: only when the server applied it).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayPurchaseFlowTest {

    private val weekly = ServerFixtures.WEEKLY
    private val tokens = ServerFixtures.TOKENS
    private val activity = Activity()

    private fun rigTest(block: suspend TestScope.(BillingTestRig) -> Unit) = runTest {
        val rig = BillingTestRig(this)
        try {
            block(rig)
        } finally {
            rig.close()
        }
    }

    private fun applied(productId: String, token: String) =
        ServerFixtures.applyResponse(ServerFixtures.appliedOk(productId, token), tier = "pro")

    /** A launch that opens Play's sheet and then reports [code] on the listener (with [purchase]). */
    private fun BillingTestRig.sheetAnswers(code: Int, purchase: com.android.billingclient.api.Purchase? = null) {
        play.onLaunch = {
            play.deliver(code, purchase?.let { listOf(it) })
            FakePlayStore.result(BillingResponseCode.OK)
        }
    }

    // ------------------------------------------------------------------
    // What reaches Play
    // ------------------------------------------------------------------

    @Test
    fun `loadProducts returns what Play found, in the order asked`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.catalog += FakePlayStore.productDetails(tokens, ProductType.INAPP)
        rig.play.catalog += FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base"))

        val products = rig.connector.loadProducts(listOf(weekly, ServerFixtures.LIFETIME, tokens))

        assertEquals("Play has no lifetime product: left out", listOf(weekly, tokens), products.map { it.productId })
    }

    @Test
    fun `a subscription is bought with the offer the caller chose, stamped with the user id`() = rigTest { rig ->
        rig.bootstrap()
        val bought = FakePlayStore.purchase(weekly, "tok-1", autoRenewing = true)
        rig.sheetAnswers(BillingResponseCode.OK, bought)
        rig.transport.enqueue(200, applied(weekly, "tok-1"))
        val product = FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base", "weekly-trial"))

        val result = rig.connector.purchase(activity, product, offerToken = "weekly-trial")

        assertTrue(result is PurchaseResult.Success)
        assertEquals(listOf("$weekly|weekly-trial|u1"), rig.play.launches)
    }

    @Test
    fun `without an offer token the subscription's first offer is bought`() = rigTest { rig ->
        rig.bootstrap()
        rig.sheetAnswers(BillingResponseCode.USER_CANCELED)

        rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base", "weekly-trial")))

        assertEquals(listOf("$weekly|weekly-base|u1"), rig.play.launches)
    }

    @Test
    fun `a one-time product is bought without an offer token`() = rigTest { rig ->
        rig.bootstrap()
        rig.sheetAnswers(BillingResponseCode.USER_CANCELED)

        rig.connector.purchase(activity, FakePlayStore.productDetails(tokens, ProductType.INAPP))

        assertEquals(listOf("$tokens|null|u1"), rig.play.launches)
    }

    @Test
    fun `a subscription with no offer fails before Play is asked`() = rigTest { rig ->
        rig.bootstrap()

        val thrown = runCatching {
            rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, emptyList()))
        }.exceptionOrNull()

        assertEquals("Invalid state: product_has_no_offers:$weekly", thrown?.message)
        assertTrue(rig.play.launches.isEmpty())
    }

    // ------------------------------------------------------------------
    // Every listener outcome while a sheet is open
    // ------------------------------------------------------------------

    @Test
    fun `every failure code on the listener ends the purchase as InvalidState with that code`() = runTest {
        @Suppress("DEPRECATION")
        val codes = listOf(
            BillingResponseCode.SERVICE_TIMEOUT, BillingResponseCode.FEATURE_NOT_SUPPORTED,
            BillingResponseCode.SERVICE_DISCONNECTED, BillingResponseCode.SERVICE_UNAVAILABLE,
            BillingResponseCode.BILLING_UNAVAILABLE, BillingResponseCode.ITEM_UNAVAILABLE,
            BillingResponseCode.DEVELOPER_ERROR, BillingResponseCode.ERROR,
            BillingResponseCode.ITEM_NOT_OWNED, BillingResponseCode.NETWORK_ERROR,
        )
        for (code in codes) {
            val rig = BillingTestRig(this)
            rig.sheetAnswers(code)

            val thrown = runCatching {
                rig.connector.purchase(activity, FakePlayStore.productDetails(tokens, ProductType.INAPP))
            }.exceptionOrNull()

            assertTrue("$code: $thrown", thrown is SalesError.InvalidState)
            assertTrue("$code: ${thrown?.message}", thrown!!.message!!.startsWith("Invalid state: billing_error_$code"))
            assertTrue("$code: nothing uploaded", rig.uploads().isEmpty())
            rig.close()
        }
    }

    @Test
    fun `the user dismissing the sheet is UserCancelled`() = rigTest { rig ->
        rig.sheetAnswers(BillingResponseCode.USER_CANCELED)

        assertEquals(
            PurchaseResult.UserCancelled,
            rig.connector.purchase(activity, FakePlayStore.productDetails(tokens, ProductType.INAPP)),
        )
    }

    @Test
    fun `an OK with no purchase in it ends the purchase instead of hanging`() = rigTest { rig ->
        rig.sheetAnswers(BillingResponseCode.OK)

        val thrown = runCatching {
            rig.connector.purchase(activity, FakePlayStore.productDetails(tokens, ProductType.INAPP))
        }.exceptionOrNull()

        assertTrue(thrown is SalesError.InvalidState)
    }

    @Test
    fun `another product's purchase arriving during a sheet takes the observer path`() = rigTest { rig ->
        rig.bootstrap()
        val other = FakePlayStore.purchase(tokens, "tok-other")
        val mine = FakePlayStore.purchase(weekly, "tok-mine", autoRenewing = true)
        rig.play.onLaunch = {
            rig.play.deliver(BillingResponseCode.OK, listOf(other))
            rig.play.deliver(BillingResponseCode.OK, listOf(mine))
            FakePlayStore.result(BillingResponseCode.OK)
        }
        // Answer each upload by the purchase in it: the two may reach the server in either order.
        rig.transport.responder = { req ->
            when {
                req.body?.contains("tok-mine") == true -> HttpTransport.Response(200, applied(weekly, "tok-mine").toByteArray())
                req.body?.contains("tok-other") == true ->
                    HttpTransport.Response(200, ServerFixtures.applyResponse(ServerFixtures.appliedOk(tokens, "tok-other")).toByteArray())
                else -> null
            }
        }

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))
        runCurrent()

        assertTrue("the sheet's outcome is its own product's", result is PurchaseResult.Success)
        assertEquals(listOf("acknowledge:tok-mine"), rig.play.acknowledgeCalls())
        assertEquals("the pack went through the observer path on its own", listOf("consume:tok-other"), rig.play.consumeCalls())
        assertEquals(1, rig.observedApplied)
    }

    // ------------------------------------------------------------------
    // Already owned (GO AI's one-subscription guard)
    // ------------------------------------------------------------------

    @Test
    fun `buying a subscription Play already holds uploads the held one and acknowledges it`() = rigTest { rig ->
        rig.bootstrap()
        val held = FakePlayStore.purchase(weekly, "tok-held", autoRenewing = true)
        rig.play.own(ProductType.SUBS, held)
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }
        rig.transport.enqueue(200, applied(weekly, "tok-held"))

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))

        assertTrue(result is PurchaseResult.Success)
        assertEquals("no new purchase: the held one is uploaded", 1, rig.uploads().size)
        assertTrue(rig.uploads().single().body!!.contains("tok-held"))
        assertEquals(listOf("acknowledge:tok-held"), rig.play.acknowledgeCalls())
    }

    @Test
    fun `already owned reported on the listener re-applies the same way`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-held", autoRenewing = true))
        rig.sheetAnswers(BillingResponseCode.ITEM_ALREADY_OWNED)
        rig.transport.enqueue(200, applied(weekly, "tok-held"))

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))

        assertTrue(result is PurchaseResult.Success)
        assertEquals(listOf("acknowledge:tok-held"), rig.play.acknowledgeCalls())
    }

    @Test
    fun `an already acknowledged held subscription is uploaded but not acknowledged again`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-held", acknowledged = true, autoRenewing = true))
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }
        rig.transport.enqueue(200, applied(weekly, "tok-held"))

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))

        assertTrue(result is PurchaseResult.Success)
        assertTrue(rig.play.acknowledgeCalls().isEmpty())
    }

    @Test
    fun `a held subscription the server cannot apply yet stays unacknowledged`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-held", autoRenewing = true))
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.rejected("verification_failed", weekly, "tok-held")))

        val thrown = runCatching {
            rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))
        }.exceptionOrNull()

        assertEquals("verification_failed", (thrown as SalesError.ReceiptUpload).code)
        assertTrue("its 3-day refund still stands", rig.play.acknowledgeCalls().isEmpty())
    }

    // ------------------------------------------------------------------
    // Fix round 1, I-1 / M-1: a re-buy of a purchase the server already applied
    // ------------------------------------------------------------------

    private fun ledgerState(rig: BillingTestRig, token: String) = rig.ledger.get(PurchaseLedger.key(token))?.state

    @Test
    fun `re-buying a subscription the server already applied only acknowledges it, server down or not`() = rigTest { rig ->
        rig.bootstrap()
        val held = FakePlayStore.purchase(weekly, "tok-held", autoRenewing = true)
        rig.play.own(ProductType.SUBS, held)
        // The first purchase: applied, but Play refused to acknowledge it.
        rig.transport.enqueue(200, applied(weekly, "tok-held"))
        repeat(3) { rig.play.acknowledgeAnswers += BillingResponseCode.ERROR }
        assertTrue(rig.buy(weekly, held) is PurchaseResult.Success)
        assertEquals(PurchaseRecord.State.APPLIED, ledgerState(rig, "tok-held"))
        // The user buys again; Play says already owned. The server is unreachable now.
        rig.transport.enqueueNetworkFailure()
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))

        val success = result as PurchaseResult.Success
        assertTrue("nothing new was charged or granted", success.alreadyApplied)
        assertEquals("no second upload", 1, rig.uploads().size)
        assertEquals("acknowledged now", 4, rig.play.acknowledgeCalls().size)
        assertEquals(PurchaseRecord.State.FINISHED, ledgerState(rig, "tok-held"))
    }

    @Test
    fun `re-buying a pack whose consume failed consumes it, with no upload and no new sale`() = rigTest { rig ->
        rig.bootstrap()
        val pack = FakePlayStore.purchase(tokens, "tok-pack")
        rig.play.own(ProductType.INAPP, pack)
        rig.transport.enqueue(200, ServerFixtures.applyResponse(ServerFixtures.appliedOk(tokens, "tok-pack")))
        repeat(3) { rig.play.consumeAnswers += BillingResponseCode.NETWORK_ERROR }
        rig.buy(tokens, pack)
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(tokens, ProductType.INAPP))

        assertTrue((result as PurchaseResult.Success).alreadyApplied)
        assertEquals(1, rig.uploads().size)
        assertEquals(4, rig.play.consumeCalls().size)
        assertTrue("the pack can be bought again", rig.play.owned[ProductType.INAPP]!!.isEmpty())
    }

    @Test
    fun `already owned, no record of it, and the server already had it - no new sale`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-held", autoRenewing = true))
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }
        rig.transport.enqueue(
            200,
            ServerFixtures.applyResponse(ServerFixtures.appliedOk(weekly, "tok-held", alreadyProcessed = true), tier = "pro"),
        )

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))

        assertTrue((result as PurchaseResult.Success).alreadyApplied)
        assertEquals(listOf("acknowledge:tok-held"), rig.play.acknowledgeCalls())
    }

    @Test
    fun `already owned and applied for the first time now is a sale`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.own(ProductType.SUBS, FakePlayStore.purchase(weekly, "tok-held", autoRenewing = true))
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }
        rig.transport.enqueue(200, applied(weekly, "tok-held"))

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))

        assertTrue("charged earlier, applied only now (an earlier upload failed)", !(result as PurchaseResult.Success).alreadyApplied)
    }

    @Test
    fun `a new purchase the retry loop finished first is still a sale, and is not uploaded again`() = rigTest { rig ->
        rig.bootstrap()
        val bought = FakePlayStore.purchase(weekly, "tok-new", autoRenewing = true, acknowledged = true)
        // The sweep got there between Play's charge and purchase()'s own upload.
        rig.ledger.put(
            PurchaseLedger.key("tok-new"),
            PurchaseRecord(weekly, PurchaseRecord.State.FINISHED, firstSeenAtMs = 0),
        )
        rig.sheetAnswers(BillingResponseCode.OK, bought)

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))

        val success = result as PurchaseResult.Success
        assertTrue("the user was charged in this purchase", !success.alreadyApplied)
        assertEquals(0, rig.uploads().size)
        assertEquals("tok-new", success.applied.single().originalTransactionId)
    }

    @Test
    fun `a purchase query Play never answers on the already-owned path gives up after 20 s`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.hangQueries = true
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }

        val thrown = runCatching {
            rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))
        }.exceptionOrNull()
        assertTrue("$thrown", thrown is SalesError.Network)
        assertEquals(BillingResponseCode.SERVICE_TIMEOUT, (thrown as SalesError.Network).billingResponseCode)

        // The purchase lock is free again: the next purchase goes ahead.
        rig.play.hangQueries = false
        rig.sheetAnswers(BillingResponseCode.USER_CANCELED)
        assertEquals(
            PurchaseResult.UserCancelled,
            rig.connector.purchase(activity, FakePlayStore.productDetails(tokens, ProductType.INAPP)),
        )
    }

    @Test
    fun `already owned but nowhere in Play's list is NotEntitled`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }

        val result = rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))

        assertEquals(PurchaseResult.NotEntitled("already_owned_purchase_not_found"), result)
    }

    @Test
    fun `already owned with Play's purchase list unreachable is a Network error, not 'not found'`() = rigTest { rig ->
        rig.bootstrap()
        rig.play.purchasesQueryCode[ProductType.SUBS] = BillingResponseCode.SERVICE_DISCONNECTED
        rig.play.onLaunch = { FakePlayStore.result(BillingResponseCode.ITEM_ALREADY_OWNED) }

        val thrown = runCatching {
            rig.connector.purchase(activity, FakePlayStore.productDetails(weekly, ProductType.SUBS, listOf("weekly-base")))
        }.exceptionOrNull()

        assertTrue(thrown is SalesError.Network)
        assertEquals(BillingResponseCode.SERVICE_DISCONNECTED, (thrown as SalesError.Network).billingResponseCode)
    }
}
