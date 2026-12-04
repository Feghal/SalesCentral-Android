package com.salescentral.sdk

import android.app.Activity
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.AcknowledgePurchaseResponseListener
import com.android.billingclient.api.AlternativeBillingOnlyAvailabilityListener
import com.android.billingclient.api.AlternativeBillingOnlyInformationDialogListener
import com.android.billingclient.api.AlternativeBillingOnlyReportingDetailsListener
import com.android.billingclient.api.BillingChoiceInfoResponseListener
import com.android.billingclient.api.BillingConfig
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingConfigResponseListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingProgramAvailabilityListener
import com.android.billingclient.api.BillingProgramInformationDialogListener
import com.android.billingclient.api.BillingProgramInformationDialogParams
import com.android.billingclient.api.BillingProgramReportingDetailsListener
import com.android.billingclient.api.BillingProgramReportingDetailsParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ConsumeResponseListener
import com.android.billingclient.api.ExternalOfferAvailabilityListener
import com.android.billingclient.api.ExternalOfferInformationDialogListener
import com.android.billingclient.api.ExternalOfferReportingDetailsListener
import com.android.billingclient.api.GetBillingChoiceInfoParams
import com.android.billingclient.api.GetBillingConfigParams
import com.android.billingclient.api.InAppMessageParams
import com.android.billingclient.api.InAppMessageResponseListener
import com.android.billingclient.api.LaunchExternalLinkParams
import com.android.billingclient.api.LaunchExternalLinkResponseListener
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.PurchasesResponseListener
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BillingClientPlayStore] over a fake [BillingClient] (Play's abstract
 * class, subclassed): the connection never hangs (audit M1) and Play's
 * acknowledge / consume answers reach the connector instead of being dropped
 * (audit I3).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BillingClientPlayStoreTest {

    /** A BillingClient whose connection and finish answers the test scripts. */
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private class FakeBillingClient : BillingClient() {
        var ready = false
        var connects = 0
        /** What startConnection does with the listener; default: never answers. */
        var onStartConnection: (BillingClientStateListener) -> Unit = {}
        var acknowledgeCode = BillingResponseCode.OK
        var consumeCode = BillingResponseCode.OK
        val finished = mutableListOf<String>()

        override fun startConnection(listener: BillingClientStateListener) {
            connects++
            onStartConnection(listener)
        }

        override fun isReady(): Boolean = ready

        override fun acknowledgePurchase(params: AcknowledgePurchaseParams, listener: AcknowledgePurchaseResponseListener) {
            finished += "acknowledge:${params.purchaseToken}"
            listener.onAcknowledgePurchaseResponse(FakePlayStore.result(acknowledgeCode))
        }

        override fun consumeAsync(params: ConsumeParams, listener: ConsumeResponseListener) {
            finished += "consume:${params.purchaseToken}"
            listener.onConsumeResponse(FakePlayStore.result(consumeCode), params.purchaseToken)
        }

        override fun endConnection() {
            ready = false
        }

        override fun getConnectionState(): Int = if (ready) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED
        override fun isFeatureSupported(feature: String): BillingResult = unused()
        override fun launchBillingFlow(activity: Activity, params: BillingFlowParams): BillingResult = unused()
        override fun showAlternativeBillingOnlyInformationDialog(activity: Activity, listener: AlternativeBillingOnlyInformationDialogListener): BillingResult = unused()
        override fun showExternalOfferInformationDialog(activity: Activity, listener: ExternalOfferInformationDialogListener): BillingResult = unused()
        override fun showInAppMessages(activity: Activity, params: InAppMessageParams, listener: InAppMessageResponseListener): BillingResult = unused()
        override fun createAlternativeBillingOnlyReportingDetailsAsync(listener: AlternativeBillingOnlyReportingDetailsListener) = unused()
        override fun createBillingProgramReportingDetailsAsync(params: BillingProgramReportingDetailsParams, listener: BillingProgramReportingDetailsListener) = unused()
        override fun createExternalOfferReportingDetailsAsync(listener: ExternalOfferReportingDetailsListener) = unused()
        override fun getBillingChoiceInfoAsync(params: GetBillingChoiceInfoParams, listener: BillingChoiceInfoResponseListener) = unused()
        var configCode = BillingResponseCode.OK
        var configCountry: String? = null
        override fun getBillingConfigAsync(params: GetBillingConfigParams, listener: BillingConfigResponseListener) {
            val config = configCountry?.let {
                val ctor = BillingConfig::class.java.getDeclaredConstructor(String::class.java)
                ctor.isAccessible = true
                ctor.newInstance("""{"countryCode":"$it"}""")
            }
            listener.onBillingConfigResponse(FakePlayStore.result(configCode), config)
        }
        override fun isAlternativeBillingOnlyAvailableAsync(listener: AlternativeBillingOnlyAvailabilityListener) = unused()
        override fun isBillingProgramAvailableAsync(program: Int, listener: BillingProgramAvailabilityListener) = unused()
        override fun isExternalOfferAvailableAsync(listener: ExternalOfferAvailabilityListener) = unused()
        override fun launchExternalLink(activity: Activity, params: LaunchExternalLinkParams, listener: LaunchExternalLinkResponseListener) = unused()
        override fun queryProductDetailsAsync(params: QueryProductDetailsParams, listener: ProductDetailsResponseListener) = unused()
        override fun queryPurchasesAsync(params: QueryPurchasesParams, listener: PurchasesResponseListener) = unused()
        override fun showBillingProgramInformationDialog(activity: Activity, params: BillingProgramInformationDialogParams, listener: BillingProgramInformationDialogListener) = unused()

        private fun unused(): Nothing = throw UnsupportedOperationException("not used by these tests")
    }

    private fun store(fake: FakeBillingClient): BillingClientPlayStore =
        BillingClientPlayStore({ _: PurchasesUpdatedListener -> fake })

    @Test
    fun `Play dropping the service before setup finishes fails the connect instead of hanging`() = runTest {
        val fake = FakeBillingClient().apply { onStartConnection = { it.onBillingServiceDisconnected() } }

        val thrown = runCatching { store(fake).ensureReady() }.exceptionOrNull()

        assertTrue(thrown is SalesError.Network)
        assertTrue(thrown!!.message!!.contains("(${BillingResponseCode.SERVICE_DISCONNECTED})"))
        assertEquals(BillingResponseCode.SERVICE_DISCONNECTED, (thrown as SalesError.Network).billingResponseCode)
    }

    @Test
    fun `a connect Play never answers times out, and the next call tries again`() = runTest {
        val fake = FakeBillingClient()
        val playStore = store(fake)

        val first = async { runCatching { playStore.ensureReady() }.exceptionOrNull() }
        advanceTimeBy(BillingClientPlayStore.CONNECT_TIMEOUT_MS + 1)
        runCurrent()
        val thrown = first.await()

        assertTrue(thrown is SalesError.Network)
        assertTrue(thrown!!.message!!.contains("timed out"))
        assertEquals("a connection Play never answered", BillingResponseCode.SERVICE_TIMEOUT, (thrown as SalesError.Network).billingResponseCode)
        // Not wedged: the connection lock was released.
        fake.onStartConnection = { fake.ready = true; it.onBillingSetupFinished(FakePlayStore.result(BillingResponseCode.OK)) }
        playStore.ensureReady()
        assertEquals(2, fake.connects)
    }

    @Test
    fun `a failed setup is a Network error carrying Play's code`() = runTest {
        val fake = FakeBillingClient().apply {
            onStartConnection = { it.onBillingSetupFinished(FakePlayStore.result(BillingResponseCode.BILLING_UNAVAILABLE, "unavailable")) }
        }

        val thrown = runCatching { store(fake).ensureReady() }.exceptionOrNull()

        assertEquals("Network error: Play Billing connection failed: unavailable (3)", thrown?.message)
        assertEquals(BillingResponseCode.BILLING_UNAVAILABLE, (thrown as SalesError.Network).billingResponseCode)
        assertEquals("not a Play Integrity failure", null, thrown.integrityErrorCode)
    }

    @Test
    fun `a ready client is not reconnected`() = runTest {
        val fake = FakeBillingClient().apply { ready = true }

        store(fake).ensureReady()

        assertEquals(0, fake.connects)
    }

    @Test
    fun `acknowledge and consume hand back Play's answer`() = runTest {
        val fake = FakeBillingClient().apply {
            acknowledgeCode = BillingResponseCode.SERVICE_UNAVAILABLE
            consumeCode = BillingResponseCode.ITEM_NOT_OWNED
        }
        val playStore = store(fake)

        assertEquals(BillingResponseCode.SERVICE_UNAVAILABLE, playStore.acknowledge("tok-1").responseCode)
        assertEquals(BillingResponseCode.ITEM_NOT_OWNED, playStore.consume("tok-2").responseCode)
        assertEquals(listOf("acknowledge:tok-1", "consume:tok-2"), fake.finished)
    }

    @Test
    fun `queryBillingCountry passes Play's answer through`() = runTest {
        val fake = FakeBillingClient().apply { configCountry = "US" }
        val playStore = store(fake)

        val ok = playStore.queryBillingCountry()
        assertEquals(BillingResponseCode.OK, ok.billingResult.responseCode)
        assertEquals("US", ok.countryCode)

        fake.configCode = BillingResponseCode.BILLING_UNAVAILABLE
        fake.configCountry = null
        val failed = playStore.queryBillingCountry()
        assertEquals(BillingResponseCode.BILLING_UNAVAILABLE, failed.billingResult.responseCode)
        assertEquals(null, failed.countryCode)
    }
}
