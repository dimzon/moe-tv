package tv.own.owntv.player

/**
 * Which rung the live ExoPlayer engine takes when a RuTube channel fails before its first picture.
 * Pure decision, pinned by tests: the engine performs the chosen action.
 *
 * RuTube channels have a single resolver-minted HLS URL — no alternate format, direct-source URL,
 * DASH route or one-session panel logic — so only the rungs that still apply to that stream live here.
 */
internal object LiveStartRungs {

    enum class Rung {
        /** Refused on the User-Agent: once more under the neutral one. */
        FALLBACK_USER_AGENT,
        /** Every hardware decoder is taken: say so and stop. */
        DECODER_EXHAUSTED,
        /** The decoder died before the first frame: again on a fresh one, see [decoderRebuildDelayMs]. */
        REBUILD_DECODER,
        /** The minted (signed, short-lived) URL was refused (404/410/403), its connection died, or its
         *  manifest came back malformed before the first frame: ask the resolver for a fresh one
         *  and open that, once. */
        RESOLVE_FRESH,
        /** Nothing left: the error, which ends the tune. */
        FAIL,
    }

    data class Input(
        /** The HTTP status the failure carried, or null when no response status was involved. */
        val httpStatus: Int?,
        val decoderFailure: Boolean,
        val decoderExhausted: Boolean,
        /** The HTTP status is an identity refusal (the User-Agent, not the request). */
        val identityRefusal: Boolean,
        /** No UA retry yet, the source sets no UA of its own, and the fallback is not already in use. */
        val fallbackUserAgentAvailable: Boolean,
        /** Decoder rebuilds this load has already spent. */
        val decoderRebuildsDone: Int,
        /** A reconnect URL provider exists and its one fresh resolve has not been spent yet. */
        val freshResolveAvailable: Boolean = false,
        /** The connection itself failed (`ERROR_CODE_IO_NETWORK_CONNECTION_FAILED`): reset, refused,
         *  timed out or unresolvable — no HTTP answer was ever received. */
        val networkFailure: Boolean = false,
        /** The manifest body did not parse (`ERROR_CODE_PARSING_MANIFEST_MALFORMED`): the edge
         *  answered 200 with something that is not an HLS manifest (an HTML stub, an empty body). */
        val manifestMalformed: Boolean = false,
    )

    /**
     * URL to reopen for the one-shot [Rung.RESOLVE_FRESH] retry, or null when the failure stands.
     *
     * A new signed URL is preferred. A malformed manifest is different from a refusal: its body
     * came from one bad edge response (empty/truncated/HTML), so the exact same URL can answer a
     * second request correctly. RuTube also mints the same token when play/options is asked twice
     * within the same second, so `fresh == current` must still reopen once rather than throwing
     * the malformed-manifest rescue away.
     */
    fun freshResolveTarget(
        currentUrl: String,
        freshUrl: String?,
        malformedManifest: Boolean,
    ): String? = when {
        !freshUrl.isNullOrBlank() && freshUrl != currentUrl -> freshUrl
        malformedManifest -> currentUrl
        else -> null
    }

    /** The rungs after the provider back-off; [Rung.FAIL] when every one is spent. */
    fun after(i: Input): Rung = when {
        i.fallbackUserAgentAvailable && i.identityRefusal -> Rung.FALLBACK_USER_AGENT
        // Checked before the rebuild, which is for a decoder that *died*, not for one that was never free.
        i.decoderExhausted -> Rung.DECODER_EXHAUSTED
        i.decoderFailure && decoderRebuildDelayMs(i.decoderRebuildsDone) != null -> Rung.REBUILD_DECODER
        // The signed URL a resolver minted was refused outright (404/410/403), or the connection to the
        // edge died before any answer (reset/refused/timeout), or answered 200 with a body that is not
        // a manifest at all: the stream may have rotated under the minted URL, or the edge node behind
        // it is the bad one — a fresh resolve re-mints the URL (and re-picks the edge through the
        // resolver's own HTTP path). This is the reconnect provider's whole purpose, spent here before
        // the first frame, where the reconnect ladder never gets to run. Measured: a RuTube livestream
        // reset by bl.rutube.ru four times in 3.9 s ended the tune with 26 s of budget unspent.
        //
        // 403 belongs here too, for one bounded attempt. It is the identity-refusal status, but on a
        // CDN entry URL it is often transient rather than about the requester: measured on TCL
        // (1.26/252), «ТНТ» and «National Geographic» got 403 on their freshly minted URLs within
        // 10 s of each other, and NatGeo opened on the SAME URL seconds later after a pre-buffer
        // reopen while «ТНТ» was written off 3.8 s into a 30 s budget. The fresh mint is the same
        // rescue the pre-buffer reopen gave by accident. 429/503 stay out: a rate limit or a
        // challenge is answered identically at every URL.
        i.freshResolveAvailable &&
            (i.httpStatus == 404 || i.httpStatus == 410 || i.httpStatus == 403 || i.networkFailure || i.manifestMalformed) -> Rung.RESOLVE_FRESH
        else -> Rung.FAIL
    }

    /**
     * How long to let the old codec go before rebuild number [rebuildsDone] + 1, or null when they are
     * spent. One rebuild was not always enough: a V4L2 decoder on a Pi 4 refused its configuration
     * right after a channel change and again on the immediate rebuild, while a manual Retry a moment
     * later played the channel. Waiting longer each time gives the hardware time to settle; three keep
     * the whole series to about 13 s, inside the default "Give up after" with room left for the other
     * engine. A shorter "Give up after" still ends the tune on time: its alarm stops the series.
     */
    fun decoderRebuildDelayMs(rebuildsDone: Int): Long? = DECODER_REBUILD_DELAYS_MS.getOrNull(rebuildsDone)

    /**
     * Whether a decoder failure *after* the channel had played should rebuild the decoder instead of
     * reconnecting. A reconnect re-prepares on the same player, and `prepare()` reuses the wedged codec
     * (see [decoderRebuildDelayMs]'s caller, which drops the whole player) — measured on an Amlogic box
     * (`OMX.amlogic.avc.decoder.awesome` setPortMode failure mid-stream): the reconnects spent the
     * ladder against a dead codec and the channel was reported given up. An exhausted decoder is
     * excluded: a rebuild cannot conjure a free instance.
     */
    fun midStreamDecoderRebuild(decoderFailure: Boolean, decoderExhausted: Boolean, rebuildsDone: Int): Boolean =
        decoderFailure && !decoderExhausted && decoderRebuildDelayMs(rebuildsDone) != null

    /**
     * Whether an open that buffered but never started is the decoder's fault: a decoder already failed
     * on this load and the video renderer is still not ready. The rebuilt codec can fail silently —
     * audio buffers, the picture never comes and no error is raised — so without this the series of
     * rebuilds ended at the first quiet failure.
     */
    fun stalledOpenIsDecoder(decoderFailedThisLoad: Boolean, videoReady: Boolean?): Boolean =
        decoderFailedThisLoad && videoReady == false

    /**
     * The mirror stall: the video renderer is ready but the audio renderer never becomes ready
     * while the buffer fills (measured on a Xiaomi MiTV, channel «СПАС»: 12083 ms buffered,
     * video=true audio=false, no frame, tune written off at 4.2 s of a 30 s budget). A rebuilt
     * player starts fresh renderers and a fresh timestamp aligner, so — like the video stall
     * above — it earns the same bounded decoder-rebuild rescue instead of an instant give-up.
     * Both halves are required: video not ready is the other stall's territory, and an audio
     * renderer that never reported (null) may simply not exist on a video-only stream.
     */
    fun stalledOpenAudioIsDecoder(videoReady: Boolean?, audioReady: Boolean?): Boolean =
        videoReady == true && audioReady == false

    /**
     * Whether a full buffer with no picture may still be a decoder that is *starting* rather than one
     * that is stuck: none has been created yet and the video renderer is not ready. Measured on an
     * Amlogic box (SEI Robotics Movix Pro, Android 11): the tunneled setup took ~6.5 s before the video
     * decoder existed, and the channel showed its first frame at 6.7 s — after the 5 s verdict that
     * wrote it off. The open deadline still bounds the wait.
     */
    fun stuckOpenIsStillStarting(decoderInitialized: Boolean, videoReady: Boolean?): Boolean =
        !decoderInitialized && videoReady == false

    /**
     * Whether a mid-stream error says the stream's *content* is unplayable here, so reconnecting only
     * fetches the same bytes and the tune should be written off instead.
     *
     * A malformed **manifest body** is deliberately not content: the playlist is fetched text, and an
     * edge answering one request with a truncated body or an HTML stub is a transport glitch the next
     * fetch (with a fresh signed URL) usually survives. Counted as content, two such glitches minutes
     * apart spent the channel even though it had played for 9–43 minutes in between (СТС on
     * Formuler-R and Hi3751V560). The first-frame path already treats it as re-fetchable
     * ([Input.manifestMalformed] → [Rung.RESOLVE_FRESH]); mid-stream the reconnect ladder, which
     * re-resolves the URL too, is the same answer. A malformed *container* stays content: there the
     * bytes themselves are the stream.
     *
     * [loaderOrStuckCause] is the engine's cause-chain scan: a loader that crashed on the data or
     * Media3's stuck-player verdict are content failures whatever the error code says.
     */
    fun midStreamIsContentFailure(errorCode: Int, loaderOrStuckCause: Boolean): Boolean {
        if (errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) return false
        return errorCode in androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..
            androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
            errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            loaderOrStuckCause
    }

    private val DECODER_REBUILD_DELAYS_MS = listOf(500L, 1_500L, 3_000L)
}
