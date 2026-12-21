package tv.own.owntv.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The provider-quirk decisions behind the live 403/black-screen fix. Everything here is pure — the
 * store is session-only in-memory state, so each test starts from a clean slate.
 */
class LiveStreamQuirksTest {

    @Before fun reset() = LiveStreamQuirks.clearForTest()
    @After fun tearDown() = LiveStreamQuirks.clearForTest()

    @Test
    fun `the host key ignores credentials, path and query but keeps the port`() {
        assertEquals("panel.example:2086", LiveStreamQuirks.hostKey("http://panel.example:2086/live/a/b/1.ts?x=1"))
        assertEquals("panel.example:2086", LiveStreamQuirks.hostKey("http://u:p@PANEL.example:2086/other.m3u8"))
        // A different port is a different origin — the traced panel's CDN and origin differ exactly here.
        assertTrue(
            LiveStreamQuirks.hostKey("http://panel.example:80/a.ts") !=
                LiveStreamQuirks.hostKey("http://panel.example:2086/a.ts"),
        )
    }

    // --- refusals -----------------------------------------------------------------------------------

    @Test
    fun `only a refusal status counts as the provider refusing us — a server fault must not`() {
        assertTrue(LiveStreamQuirks.isEdgeRefusal(403))
        assertTrue(LiveStreamQuirks.isEdgeRefusal(404))
        assertTrue(LiveStreamQuirks.isEdgeRefusal(410))
        assertFalse(LiveStreamQuirks.isEdgeRefusal(500))
        assertFalse(LiveStreamQuirks.isEdgeRefusal(502))
        assertFalse(LiveStreamQuirks.isEdgeRefusal(200))
    }

    @Test
    fun `one refusal is not enough to give up on the load`() {
        // A single 403 can be a segment that rolled out of the window mid-flight; the load-error policy
        // absorbs that with one quick retry. Only a second, *different* refused segment is the signature.
        assertTrue(LiveStreamQuirks.REFUSALS_BEFORE_HANDOFF > 1)
    }

    @Test
    fun `a WAF refusal is worth a different identity, a server fault is not`() {
        assertTrue(LiveStreamQuirks.isIdentityRefusal(403))
        assertTrue(LiveStreamQuirks.isIdentityRefusal(503))
        assertFalse(LiveStreamQuirks.isIdentityRefusal(404))
        assertFalse(LiveStreamQuirks.isIdentityRefusal(500))
    }

    @Test
    fun `a panel blocklisting the default User-Agent is remembered panel-wide`() {
        val taught = "http://cf.example:2086/live/u/p/1.m3u8"
        assertFalse(LiveStreamQuirks.blocksDefaultUserAgent("http://cf.example:2086/live/u/p/2.ts"))
        LiveStreamQuirks.rememberBlocksDefaultUserAgent(taught)
        assertTrue(LiveStreamQuirks.blocksDefaultUserAgent("http://cf.example:2086/live/u/p/2.ts"))
        assertFalse(LiveStreamQuirks.blocksDefaultUserAgent("http://good.example:2086/live/u/p/2.ts"))
    }

    @Test
    fun `the panel's own refusal wording is kept per status`() {
        val url = "http://limit.example:80/live/u/p/1.ts"
        LiveStreamQuirks.rememberProviderMessage(url, 429, "Channel limit has been reached")
        assertEquals("Channel limit has been reached", LiveStreamQuirks.providerMessage(url, 429))
        // Quoting the "channel limit" line under a later 404 would be worse than no message at all.
        assertNull(LiveStreamQuirks.providerMessage(url, 404))
        assertNull(LiveStreamQuirks.providerMessage("http://other.example/live/u/p/1.ts", 429))
    }

    // --- "this stream can't meet the pre-roll" -----------------------------------------------------

    @Test
    fun `a pre-roll the stream can never satisfy is learned per stream, not per panel`() {
        // It is a property of one feed's bitrate: the same provider's HD channels satisfy it fine.
        val broken = "http://panel.example:80/live/u/p/4k.ts"
        val neighbour = "http://panel.example:80/live/u/p/sd.ts"
        LiveStreamQuirks.rememberPrerollDefeated(broken)
        assertTrue(LiveStreamQuirks.defeatsPreroll(broken))
        assertFalse(LiveStreamQuirks.defeatsPreroll(neighbour))
    }
}
