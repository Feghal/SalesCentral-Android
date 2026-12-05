package com.salescentral.sdk

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A session adopted from [SalesClient.linkAccount] (a switched holder token) is marked next to the
 * token. When a tokenless re-mint (`403 token_key_mismatch`) or a non-attest 401 wipe replaces it,
 * the SDK announces it — [SalesCentral.sessionReplaced] — so the app links again; the install's own
 * session never announces anything.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionReplacedTest {

    private fun userJson(id: String) = """{ "id": "$id", "premium": { "tier": "free" }, "credits": { "balance": 5 } }"""

    private class Rig(val tokens: InMemoryTokenStore = InMemoryTokenStore()) {
        val transport = FakeTransport()
        val client = TestFixtures.client(transport, tokens)

        /** The token the client held at each announcement (the re-mint's, when one ran first). */
        val announced = mutableListOf<String?>()

        init {
            client.onSessionReplaced = { announced += tokens.read() }
        }
    }

    private suspend fun Rig.bootstrap() {
        transport.enqueue(200, TestFixtures.bundleJson())
        client.ensureUser()
    }

    private suspend fun Rig.switchToHolder() {
        transport.enqueue(200, """{ "ok": true, "switched": true, "token": "jwt-holder", "user": ${userJson("holder")} }""")
        transport.enqueue(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"))
        assertTrue(client.linkAccount("id-tok").switched)
    }

    /** spendCredits answered 403 token_key_mismatch: a tokenless re-mint (the install's own user), then the retry. */
    private suspend fun Rig.spendThroughRemint() {
        transport.enqueue(403, """{ "error": "token_key_mismatch" }""")
        transport.enqueue(200, TestFixtures.bundleJson().replace("jwt-1", "jwt-remint"))
        transport.enqueue(200, """{ "balance": 4, "locked": 0 }""")
        client.spendCredits(1, "x")
        val remint = transport.requests[transport.requests.size - 2]
        assertTrue(remint.url.endsWith("/aaaaaaaaaaaa"))
        assertNull("the re-mint is tokenless", remint.headers["x-user-token"])
    }

    private suspend fun Rig.wipeWith401() {
        transport.enqueue(401, """{ "error": "invalid_user_token" }""")
        val thrown = runCatching { client.ensureUser() }.exceptionOrNull()
        assertEquals(401, (thrown as SalesError.Http).status)
        assertNull(tokens.read())
    }

    @Test
    fun `a switch marks the session next to the token`() = runTest {
        val rig = Rig()
        rig.bootstrap()
        assertFalse(rig.tokens.readLinkedSession())

        rig.switchToHolder()

        assertTrue(rig.tokens.readLinkedSession())
        assertTrue(rig.announced.isEmpty())
    }

    @Test
    fun `a 403 re-mint of a linked session announces it, once the re-mint landed`() = runTest {
        val rig = Rig()
        rig.bootstrap()
        rig.switchToHolder()

        rig.spendThroughRemint()

        assertEquals("announced after the re-mint, with its session in place", listOf<String?>("jwt-remint"), rig.announced)
        assertFalse("the re-minted session is the install's own", rig.tokens.readLinkedSession())
    }

    @Test
    fun `a 401 wipe of a linked session announces it`() = runTest {
        val rig = Rig()
        rig.bootstrap()
        rig.switchToHolder()

        rig.wipeWith401()

        assertEquals(listOf<String?>(null), rig.announced)
        assertFalse(rig.tokens.readLinkedSession())
    }

    @Test
    fun `the install's own session never announces - a bootstrap, then a re-mint and a wipe`() = runTest {
        val rig = Rig()
        rig.bootstrap()

        rig.spendThroughRemint()
        rig.wipeWith401()

        assertTrue(rig.announced.isEmpty())
    }

    @Test
    fun `a link that does not switch leaves the mark as it is`() = runTest {
        val rig = Rig()
        rig.bootstrap()
        rig.transport.enqueue(200, """{ "ok": true, "switched": false, "user": ${userJson("u1")} }""")
        assertFalse(rig.client.linkAccount("id-tok").switched)
        assertFalse("an unlinked session stays unmarked", rig.tokens.readLinkedSession())

        rig.switchToHolder()
        rig.transport.enqueue(200, """{ "ok": true, "switched": false, "user": ${userJson("holder")} }""")
        assertFalse(rig.client.linkAccount("id-tok").switched)

        assertTrue("the holder's session is still the switched one", rig.tokens.readLinkedSession())
    }

    @Test
    fun `the mark survives a restart and a no-switch link, and a later 403 re-mint still announces`() = runTest {
        val tokens = InMemoryTokenStore()
        val before = Rig(tokens)
        before.bootstrap()
        before.switchToHolder()

        // A new process: a new client over the same stored token and mark. The app links again at
        // start-up; the server answers rule 1 (already the holder): switched false.
        val after = Rig(tokens)
        after.transport.enqueue(200, TestFixtures.bundleJson(userId = "holder").replace("jwt-1", "jwt-holder"))
        after.client.ensureUser()
        after.transport.enqueue(200, """{ "ok": true, "switched": false, "user": ${userJson("holder")} }""")
        assertFalse(after.client.linkAccount("id-tok").switched)
        assertTrue(tokens.readLinkedSession())

        after.spendThroughRemint()

        assertEquals(listOf<String?>("jwt-remint"), after.announced)
    }

    @Test
    fun `restorePurchases clears the mark - a later wipe is silent`() = runTest {
        val rig = Rig()
        rig.bootstrap()
        rig.switchToHolder()

        rig.transport.enqueue(200, """{ "token": "jwt-restored", "user": ${userJson("owner")}, "restored": true }""")
        rig.client.restorePurchases(receipts = listOf("""{"platform":"google_play"}"""))
        assertFalse(rig.tokens.readLinkedSession())
        rig.wipeWith401()

        assertTrue(rig.announced.isEmpty())
    }

    @Test
    fun `clearUser clears the mark - the next session's wipe is silent`() = runTest {
        val rig = Rig()
        rig.bootstrap()
        rig.switchToHolder()

        rig.client.clearUser()
        assertFalse(rig.tokens.readLinkedSession())
        rig.bootstrap()
        rig.wipeWith401()

        assertTrue(rig.announced.isEmpty())
    }

    @Test
    fun `SalesCentral sessionReplaced delivers to a collector and never suspends the emitter`() = runTest {
        // No collector: the announcement is dropped (replay 0) without blocking.
        SalesCentral.announceSessionReplaced()
        assertTrue(SalesCentral.sessionReplaced.replayCache.isEmpty())

        val received = async { SalesCentral.sessionReplaced.first() }
        runCurrent()
        SalesCentral.announceSessionReplaced()
        SalesCentral.announceSessionReplaced()
        assertEquals(Unit, received.await())
    }
}
