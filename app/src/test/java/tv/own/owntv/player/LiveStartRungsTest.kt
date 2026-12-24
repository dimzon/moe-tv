package tv.own.owntv.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.player.PlaybackDefaults
import tv.own.owntv.player.LiveStartRungs.Rung

class LiveStartRungsTest {

    private val none = LiveStartRungs.Input(
        httpStatus = null,
        decoderFailure = false,
        decoderExhausted = false,
        identityRefusal = false,
        fallbackUserAgentAvailable = true,
        decoderRebuildsDone = 0,
    )

    @Test
    fun `after the back-off, in order`() {
        assertEquals(Rung.FALLBACK_USER_AGENT, LiveStartRungs.after(none.copy(identityRefusal = true, decoderFailure = true)))
        assertEquals(Rung.DECODER_EXHAUSTED, LiveStartRungs.after(none.copy(decoderExhausted = true, decoderFailure = true)))
        assertEquals(Rung.REBUILD_DECODER, LiveStartRungs.after(none.copy(decoderFailure = true)))
        assertEquals(Rung.FAIL, LiveStartRungs.after(none))
    }

    @Test
    fun `a refused minted URL is re-resolved once before the first frame`() {
        // Measured: a RuTube signed index.m3u8 answering 404 ~3.6 s into the tune ended it at once,
        // with the whole 30 s budget unspent — the fresh-resolve rung spends one resolve on it first.
        val refused = none.copy(httpStatus = 404, freshResolveAvailable = true)
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(refused))
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(refused.copy(httpStatus = 410)))
        // Spent, unavailable, or a refusal that is not about the minted URL: no rung.
        assertEquals(Rung.FAIL, LiveStartRungs.after(refused.copy(freshResolveAvailable = false)))
        assertEquals(Rung.FAIL, LiveStartRungs.after(refused.copy(httpStatus = 429)))
        assertEquals(Rung.FAIL, LiveStartRungs.after(refused.copy(httpStatus = null)))
        // 403 earns the same one fresh mint: on a CDN entry URL it is often transient (measured on
        // TCL 1.26: two channels 403'd within 10 s and the same URL opened seconds later). The rung
        // is one-shot, so a genuine block still ends the tune after this one attempt.
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(refused.copy(httpStatus = 403)))
        // With the UA retry still available the identity answer comes first, as before.
        assertEquals(Rung.FALLBACK_USER_AGENT, LiveStartRungs.after(refused.copy(httpStatus = 403, identityRefusal = true)))
        // …but a dead decoder on the same load is still rebuilt/tried first.
        assertEquals(Rung.REBUILD_DECODER, LiveStartRungs.after(refused.copy(decoderFailure = true)))
    }

    @Test
    fun `a dead connection to the minted URL is also re-resolved once`() {
        // Measured (Xiaomi, Android 16): bl.rutube.ru reset the connection four times in 3.9 s and
        // the tune ended at once with 26 s of budget left — a fresh resolve re-mints the signed URL
        // and re-picks the edge node through the resolver's own HTTP path.
        val reset = none.copy(
            httpStatus = null,
            freshResolveAvailable = true,
            networkFailure = true,
        )
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(reset))
        // No provider (Multiview tile) or the one fresh resolve already spent: the failure stands as before.
        assertEquals(Rung.FAIL, LiveStartRungs.after(reset.copy(freshResolveAvailable = false)))
    }

    @Test
    fun `a malformed manifest from the minted URL is also re-resolved once`() {
        // Measured (SaluteTV): the minted index.m3u8 answered 200 with a body that is not an
        // HLS manifest at all (555 ms into the tune, whole budget unspent). No HTTP status and
        // no connection failure, so the fresh mint is the same one-shot rescue as for a refusal.
        val malformed = none.copy(
            httpStatus = null,
            freshResolveAvailable = true,
            manifestMalformed = true,
        )
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(malformed))
        // Spent/unavailable: the failure stands. A dead decoder still wins precedence.
        assertEquals(Rung.FAIL, LiveStartRungs.after(malformed.copy(freshResolveAvailable = false)))
        assertEquals(Rung.REBUILD_DECODER, LiveStartRungs.after(malformed.copy(decoderFailure = true)))
    }

    @Test
    fun `a malformed manifest retries the same URL when play-options returns it again`() {
        val current = "https://bl.rutube.ru/livestream/abc/index.m3u8?s=old&e=1&scheme=https"
        val fresh = "https://bl.rutube.ru/livestream/abc/index.m3u8?s=new&e=2&scheme=https"
        assertEquals(fresh, LiveStartRungs.freshResolveTarget(current, fresh, malformedManifest = false))
        assertNull(LiveStartRungs.freshResolveTarget(current, current, malformedManifest = false))
        assertNull(LiveStartRungs.freshResolveTarget(current, null, malformedManifest = false))

        // RuTube mints the same signed URL when play/options is asked again within one time tick;
        // an empty HTML/body answer on that URL is still one bad edge response and must be retried.
        assertEquals(current, LiveStartRungs.freshResolveTarget(current, current, malformedManifest = true))
        assertEquals(current, LiveStartRungs.freshResolveTarget(current, null, malformedManifest = true))
        assertEquals(current, LiveStartRungs.freshResolveTarget(current, " ", malformedManifest = true))
        assertEquals(fresh, LiveStartRungs.freshResolveTarget(current, fresh, malformedManifest = true))
    }

    @Test
    fun `a decoder that dies mid-stream rebuilds instead of reconnecting on the wedged codec`() {
        assertTrue(LiveStartRungs.midStreamDecoderRebuild(decoderFailure = true, decoderExhausted = false, rebuildsDone = 0))
        assertTrue(LiveStartRungs.midStreamDecoderRebuild(decoderFailure = true, decoderExhausted = false, rebuildsDone = 2))
        // Exhausted, spent, or not a decoder failure: the reconnect ladder keeps the channel.
        assertFalse(LiveStartRungs.midStreamDecoderRebuild(decoderFailure = true, decoderExhausted = true, rebuildsDone = 0))
        assertFalse(LiveStartRungs.midStreamDecoderRebuild(decoderFailure = true, decoderExhausted = false, rebuildsDone = 3))
        assertFalse(LiveStartRungs.midStreamDecoderRebuild(decoderFailure = false, decoderExhausted = false, rebuildsDone = 0))
    }

    @Test
    fun `a decoder that dies before the first frame is rebuilt three times, waiting longer each time`() {
        val dead = none.copy(decoderFailure = true)
        assertEquals(listOf(500L, 1_500L, 3_000L), (0..2).map { LiveStartRungs.decoderRebuildDelayMs(it) })
        for (done in 0..2) assertEquals(Rung.REBUILD_DECODER, LiveStartRungs.after(dead.copy(decoderRebuildsDone = done)))
        assertNull(LiveStartRungs.decoderRebuildDelayMs(3))
        assertEquals(Rung.FAIL, LiveStartRungs.after(dead.copy(decoderRebuildsDone = 3)))
    }

    @Test
    fun `the rebuilds leave most of the default give-up budget`() {
        // An attempt fails about two seconds in (codec start plus the first sample), so the three waits
        // and four attempts must stay inside half of the budget.
        val waits = (0..2).sumOf { LiveStartRungs.decoderRebuildDelayMs(it)!! }
        assertTrue(waits + 4 * 2_000L <= PlaybackDefaults.LIVE_TUNE_BUDGET_SECS * 1_000L / 2)
    }

    @Test
    fun `an open stalled with the video not ready is a decoder failure only after one`() {
        assertTrue(LiveStartRungs.stalledOpenIsDecoder(decoderFailedThisLoad = true, videoReady = false))
        assertFalse(LiveStartRungs.stalledOpenIsDecoder(decoderFailedThisLoad = false, videoReady = false))
        assertFalse(LiveStartRungs.stalledOpenIsDecoder(decoderFailedThisLoad = true, videoReady = true))
        assertFalse(LiveStartRungs.stalledOpenIsDecoder(decoderFailedThisLoad = true, videoReady = null))
    }

    @Test
    fun `a stalled open with video ready and audio never ready is a renderer stall`() {
        // Measured (Xiaomi MiTV, «СПАС»): 12083ms buffered, video=true audio=false, no frame.
        assertTrue(LiveStartRungs.stalledOpenAudioIsDecoder(videoReady = true, audioReady = false))
        // Both ready or both not: not this stall.
        assertFalse(LiveStartRungs.stalledOpenAudioIsDecoder(videoReady = true, audioReady = true))
        assertFalse(LiveStartRungs.stalledOpenAudioIsDecoder(videoReady = false, audioReady = false))
        // Unreported sides prove nothing (a video-only stream has no audio renderer to report).
        assertFalse(LiveStartRungs.stalledOpenAudioIsDecoder(videoReady = null, audioReady = false))
        assertFalse(LiveStartRungs.stalledOpenAudioIsDecoder(videoReady = true, audioReady = null))
    }

    @Test
    fun `an open with no decoder yet is still starting, not stuck`() {
        assertTrue(LiveStartRungs.stuckOpenIsStillStarting(decoderInitialized = false, videoReady = false))
        assertFalse(LiveStartRungs.stuckOpenIsStillStarting(decoderInitialized = true, videoReady = false))
        assertFalse(LiveStartRungs.stuckOpenIsStillStarting(decoderInitialized = false, videoReady = true))
        // No video renderer has reported: not the silent decoder this waits for.
        assertFalse(LiveStartRungs.stuckOpenIsStillStarting(decoderInitialized = false, videoReady = null))
    }

    @Test
    fun `a malformed manifest mid-stream is re-fetched, not written off as content`() {
        // Measured (СТС on Formuler-R and Hi3751V560): the playlist body came back unparseable after
        // 9-43 min of playback; two glitches minutes apart spent the channel. The body is fetched
        // text, so the reconnect ladder (which re-resolves the URL) gets to retry it.
        assertFalse(LiveStartRungs.midStreamIsContentFailure(PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED, loaderOrStuckCause = false))
        // A container that does not parse IS the stream's bytes: reconnecting cannot change it.
        assertTrue(LiveStartRungs.midStreamIsContentFailure(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, loaderOrStuckCause = false))
        assertTrue(LiveStartRungs.midStreamIsContentFailure(PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED, loaderOrStuckCause = false))
        assertTrue(LiveStartRungs.midStreamIsContentFailure(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, loaderOrStuckCause = false))
        // The loader crashed on the data or Media3's stuck-player verdict: content whatever the code.
        assertTrue(LiveStartRungs.midStreamIsContentFailure(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, loaderOrStuckCause = true))
        // A plain connection failure stays retryable.
        assertFalse(LiveStartRungs.midStreamIsContentFailure(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, loaderOrStuckCause = false))
    }

    @Test
    fun `no user-agent retry once it is spent or the source sets its own`() {
        assertEquals(Rung.FAIL, LiveStartRungs.after(none.copy(identityRefusal = true, fallbackUserAgentAvailable = false)))
    }
}
