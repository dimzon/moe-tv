package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.media3.common.PlaybackException
import tv.own.owntv.core.player.PlaybackDefaults
import tv.own.owntv.player.LiveStartRungs.Rung

class LiveStartRungsTest {

    private val none = LiveStartRungs.Input(
        containerUnsupported = false, formatFailure = false, httpStatus = null, decoderFailure = false, decoderExhausted = false,
        identityRefusal = false, activeIsHls = false, activeIsDash = false, responseWasHls = false,
        responseWasDash = false, hlsFromHostLesson = false, redirectedHlsRetryDone = false,
        redirectedDashRetryDone = false, sessionLimitSeen = false, sessionLimitRetryDone = false,
        fallbackUserAgentAvailable = true, decoderRebuildsDone = 0, altFormatRetryDone = false,
        directSourceUseful = false,
    )

    @Test
    fun `a ts endpoint that answered HLS reopens as HLS, once`() {
        val i = none.copy(responseWasHls = true, containerUnsupported = true, formatFailure = true)
        assertEquals(Rung.REDIRECT_HLS, LiveStartRungs.before(i))
        assertNull(LiveStartRungs.before(i.copy(redirectedHlsRetryDone = true)))
        assertNull(LiveStartRungs.before(i.copy(activeIsHls = true)))
    }

    @Test
    fun `a wrong HLS lesson, DASH and the session wait`() {
        assertEquals(Rung.DROP_HOST_HLS_LESSON, LiveStartRungs.before(none.copy(hlsFromHostLesson = true, formatFailure = true)))
        // An offline channel 404s on its manifest whatever the panel serves: not proof the lesson is wrong.
        assertNull(LiveStartRungs.before(none.copy(hlsFromHostLesson = true, formatFailure = true, httpStatus = 404)))
        // Any status, and any failure that is not about the format, leaves the lesson for the ladder.
        for (status in listOf(410, 500)) {
            assertNull(LiveStartRungs.before(none.copy(hlsFromHostLesson = true, formatFailure = true, httpStatus = status)))
        }
        assertNull(LiveStartRungs.before(none.copy(hlsFromHostLesson = true)))
        // A lesson-free load never drops it, whatever failed.
        assertNull(LiveStartRungs.before(none.copy(formatFailure = true)))
        assertEquals(Rung.REDIRECT_DASH, LiveStartRungs.before(none.copy(responseWasDash = true, containerUnsupported = true)))
        assertNull(LiveStartRungs.before(none.copy(responseWasDash = true, containerUnsupported = true, activeIsDash = true)))
        assertEquals(Rung.SESSION_WAIT, LiveStartRungs.before(none.copy(sessionLimitSeen = true)))
        assertNull(LiveStartRungs.before(none.copy(sessionLimitSeen = true, sessionLimitRetryDone = true)))
    }

    @Test
    fun `after the back-off, in order`() {
        assertEquals(Rung.FALLBACK_USER_AGENT, LiveStartRungs.after(none.copy(identityRefusal = true, decoderFailure = true)))
        assertEquals(Rung.DECODER_EXHAUSTED, LiveStartRungs.after(none.copy(decoderExhausted = true, decoderFailure = true)))
        assertEquals(Rung.REBUILD_DECODER, LiveStartRungs.after(none.copy(decoderFailure = true, formatFailure = true)))
        assertEquals(Rung.ALT_FORMAT, LiveStartRungs.after(none.copy(decoderFailure = true, decoderRebuildsDone = 3, formatFailure = true)))
        assertEquals(Rung.DIRECT_SOURCE, LiveStartRungs.after(none.copy(formatFailure = true, altFormatRetryDone = true, directSourceUseful = true)))
        assertEquals(Rung.FAIL, LiveStartRungs.after(none))
    }

    @Test
    fun `resolver URLs do not invent a sibling format but direct source still works`() {
        val resolver = none.copy(formatFailure = true, httpStatus = 404, allowAlternateFormat = false)
        assertEquals(Rung.FAIL, LiveStartRungs.after(resolver))
        assertEquals(
            Rung.DIRECT_SOURCE,
            LiveStartRungs.after(resolver.copy(directSourceUseful = true)),
        )
        assertEquals(Rung.ALT_FORMAT, LiveStartRungs.after(resolver.copy(allowAlternateFormat = true)))
    }

    @Test
    fun `a refused minted URL is re-resolved once before the first frame`() {
        // Measured: a RuTube signed index.m3u8 answering 404 ~3.6 s into the tune ended it at once,
        // with the whole 30 s budget unspent — the fresh-resolve rung spends one resolve on it first.
        val refused = none.copy(formatFailure = true, httpStatus = 404, allowAlternateFormat = false, freshResolveAvailable = true)
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(refused))
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(refused.copy(httpStatus = 410)))
        // A fresh mint beats the speculative addresses (alt format, direct source): it is the same
        // channel, re-minted, not a guessed sibling.
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(refused.copy(allowAlternateFormat = true, directSourceUseful = true)))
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
            httpStatus = null, allowAlternateFormat = false,
            freshResolveAvailable = true, networkFailure = true,
        )
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(reset))
        // No provider (stable panel URL, Multiview tile) or the one fresh resolve already spent
        // (the engine folds both into freshResolveAvailable): the failure stands as before.
        assertEquals(Rung.FAIL, LiveStartRungs.after(reset.copy(freshResolveAvailable = false)))
        // A network failure is not a format verdict: nothing is learned about sibling endpoints.
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(reset.copy(allowAlternateFormat = true)))
    }

    @Test
    fun `a malformed manifest from the minted URL is also re-resolved once`() {
        // Measured (SaluteTV): the minted index.m3u8 answered 200 with a body that is not an
        // HLS manifest at all (555 ms into the tune, whole budget unspent). No HTTP status and
        // no connection failure, so neither the 404 rule nor the network rule fired, and the
        // alternate-format rung is disallowed for resolver URLs — the tune died at once. A
        // fresh mint is the same one-shot rescue as for a refusal.
        val malformed = none.copy(
            formatFailure = true, httpStatus = null, allowAlternateFormat = false,
            freshResolveAvailable = true, manifestMalformed = true,
        )
        assertEquals(Rung.RESOLVE_FRESH, LiveStartRungs.after(malformed))
        // Spent/unavailable: the failure stands. A dead decoder still wins precedence.
        assertEquals(Rung.FAIL, LiveStartRungs.after(malformed.copy(freshResolveAvailable = false)))
        assertEquals(Rung.REBUILD_DECODER, LiveStartRungs.after(malformed.copy(decoderFailure = true)))
        // Without the malformed flag the same input stays a plain format failure (no rung).
        assertEquals(Rung.FAIL, LiveStartRungs.after(malformed.copy(manifestMalformed = false)))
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
