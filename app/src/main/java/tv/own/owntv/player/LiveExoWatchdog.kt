package tv.own.owntv.player

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.first

/**
 * Everything that decides a live channel on ExoPlayer is not working, and that the ladder's next rung
 * — or the failure — should follow.
 *
 * **This is the part that makes live TV survive real hardware.** The engine itself opens a stream and
 * reports what happens; none of that says when to stop believing it. These verdicts were each added
 * because a real channel on a real device failed in a way nothing else caught:
 *
 * - **A picture that never arrives while the audio plays.** ExoPlayer never errors, so nothing times
 *   out — the user simply watches a black screen with sound.
 * - **Signed segment URLs the provider refuses.** Media3 can only re-issue the URL it already
 *   resolved, so no retry on the same playlist snapshot can recover it.
 * - **A stream that opens its playlist and then delivers nothing.** No frame, no error. The engine's
 *   own stall watchdog is armed only *after* the first successful play, so nothing fires and the
 *   spinner sits there for ever.
 * - **No decodable audio track.** Audio none of the box's decoders can handle plays silently and
 *   forever.
 * - **Played, then froze.** The engine's reconnect ladder is deliberately patient — well over two
 *   minutes of frozen picture before it admits defeat — which is far longer than a user will watch a
 *   still frame before blaming the app.
 *
 * It lived inside the television's `LiveViewModel` until the tune orchestration moved here. Nothing
 * here knows what a television is. It talks to a [LivePreviewEngine] and calls back.
 *
 * **Every verdict is gated on [stillOurs].** A watchdog outlives the tune that armed it — the user
 * zaps, or backs out to the preview pane — and firing after that would stop a stream nobody complained
 * about. On the television's single-Activity player that stream can be a completely different channel.
 */
class LiveExoWatchdog(
    private val engine: LivePreviewEngine,
    /**
     * Whether the channel this watchdog was armed for is still the one playing on this engine. False
     * ends the watch silently — a newer tune owns the engine now.
     */
    private val stillOurs: () -> Boolean,
    /** Hand the channel to the next rung of the ladder, saying why in words a support log can use. */
    private val handOver: suspend (reason: String) -> Unit,
    /** The channel produced a picture: the opening budget has been met and its alarm can stand down. */
    private val onOpened: () -> Unit,
    /**
     * Give back a budget that was spent on a wait the app agreed to — an HTTP 429 with a
     * `Retry-After`, which is the panel naming the second this channel frees up.
     */
    private val postponeDeadline: (Long) -> Unit,
    /** One line per decision, for the support log. */
    private val log: (String) -> Unit,
) {

    /**
     * Watch a freshly started channel until it opens, fails, or proves it never will.
     *
     * Returns when the outcome is settled. A channel that opens continues into [watchAfterFirstFrame]
     * rather than returning, because "it started" is not the end of the story.
     */
    suspend fun watch(channelName: String) = coroutineScope {
        // The tune this watchdog was armed for. If a newer play() has run by the time an ERROR is
        // observed, the error belongs to that newer tune — the one diagnostic that tells the two apart
        // in a report.
        val armedTune = engine.tuneNumber
        // A pre-first-frame handover is final for this watch instance: once a side condition or an
        // ERROR hands the tune to the controller, the controller either abandons it or starts a fresh
        // attempt with a new watchdog. Without this gate the main state waiter can wake on the ERROR
        // that abandon() just published and file the same terminal LIVE_NO_FALLBACK a second time
        // (seen on NBA TV: two events 5 ms apart, IDLE and BUFFERING, for one tuned attempt).
        val openingHandover = HandoverGate()
        val handOverOpening: suspend (String) -> Unit = { reason ->
            if (stillOurs()) openingHandover.once { handOver(reason) }
        }
        // Runs alongside the terminal-state wait below: audio and position can be progressing fine, so
        // ExoPlayer never reaches ERROR, while a video track never renders a single frame.
        launch {
            engine.noVideoDetected.first { it }
            handOverOpening("no video frame rendered (audio plays, no picture)")
        }
        launch {
            engine.segmentsRefused.first { it }
            handOverOpening("provider refuses ExoPlayer's signed segment URLs")
        }

        // Bounded, because "neither" is a real outcome. A pre-buffer is requested silence: 10s of it
        // means the first frame is *supposed* to be ~10s out, so the deadline moves with it or every
        // pre-buffered channel looks stuck.
        val openBudgetMs = OPEN_TIMEOUT_MS + engine.activePrerollSecs.coerceAtLeast(0) * 1000L
        var terminal: LivePreviewEngine.State?
        var waitsSeen = 0
        var rebuildsSeen = 0
        while (true) {
            terminal = withTimeoutOrNull(openBudgetMs) {
                engine.state.first {
                    it == LivePreviewEngine.State.PLAYING || it == LivePreviewEngine.State.ERROR
                }
            }
            if (terminal != null) break
            if (!stillOurs()) return@coroutineScope
            val waits = engine.providerBackOffsSpent
            val waited = engine.providerBackOff.value != null || waits != waitsSeen
            // A decoder rebuild started since the last deadline: the engine is still trying a channel
            // whose data arrives. Its rebuilds are finite, and this time IS charged to the whole-tune
            // budget, so "Give up after" still ends it on time.
            val rebuilds = engine.decoderRebuildsSpent
            val rebuilt = rebuilds != rebuildsSeen
            // Nothing pending, no new wait and no new rebuild since the last deadline → a stuck open.
            if (!waited && !rebuilt) break
            waitsSeen = waits
            rebuildsSeen = rebuilds
            // The budget just spent was the panel's own countdown, not this channel failing to open,
            // so give it back — otherwise the whole-tune deadline would abandon a channel that is
            // simply queued behind a wait we agreed to.
            if (waited) postponeDeadline(openBudgetMs)
        }
        if (!stillOurs()) return@coroutineScope

        if (terminal == null) {
            handOverOpening("ExoPlayer never opened it (${openBudgetMs / 1000}s, no frame and no error)")
            return@coroutineScope
        }
        if (terminal == LivePreviewEngine.State.ERROR) {
            // onPlayerError assigns the state before the detail, and a collector can resume inline on
            // Dispatchers.Main.immediate — so yield first, or the detail is always read as null.
            yield()
            log("'$channelName' saw ERROR while opening: watchdog tune=#$armedTune, engine tune=#${engine.tuneNumber}")
            handOverOpening("ExoPlayer error before first frame: ${engine.errorInfo.value?.raw ?: engine.error.value}")
            return@coroutineScope
        }

        // One unconditional line per tune saying whether ExoPlayer ever opened it. Without this a
        // support log shows the tune and then nothing at all, which reads identically whether the
        // channel played, wedged with the watchers still waiting, or the watcher never ran.
        log("'$channelName' opened on ExoPlayer")
        onOpened()
        // Give the track list a moment to settle, then hand silently-unplayable streams to the ladder.
        delay(TRACK_SETTLE_MS)
        if (!stillOurs()) return@coroutineScope
        if (engine.audioUnsupported.value) {
            handOver("no decodable audio track")
            return@coroutineScope
        }
        watchAfterFirstFrame(channelName)
    }

    /**
     * Keep watching a channel that HAS opened, and hand it over if it then wedges for good.
     *
     * A brief re-buffer is not that — it is normal on live television and the engine recovers by
     * itself — so only a stall that outlasts [STALL_HANDOFF_MS] counts. Nothing here fires while the
     * channel is playing.
     */
    private suspend fun watchAfterFirstFrame(channelName: String) {
        var lastLoggedMs = 0L
        while (stillOurs()) {
            // Suspends for as long as the channel is healthy — LOADING means buffering or reconnecting.
            val left = engine.state.first { it != LivePreviewEngine.State.PLAYING }
            if (!stillOurs()) return
            if (left == LivePreviewEngine.State.IDLE) return // stopped or zapped away — not our business
            // Throttled: a stream that re-buffers several times a second would otherwise fill the log.
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastLoggedMs >= STALL_LOG_THROTTLE_MS) {
                lastLoggedMs = nowMs
                log("'$channelName' stopped playing (state=$left) — ${STALL_HANDOFF_MS / 1000}s to recover")
            }
            var recovered = if (left == LivePreviewEngine.State.ERROR) {
                null
            } else {
                withTimeoutOrNull(STALL_HANDOFF_MS) {
                    engine.state.first { it != LivePreviewEngine.State.LOADING }
                }
            }
            if (!stillOurs()) return
            // Out of time, but the engine's reconnect is receiving data: it is refilling, not dead, and
            // handing over now would throw away a stream about to show a picture.
            if (left != LivePreviewEngine.State.ERROR && recovered == null && engine.receivingData) {
                log("'$channelName' still stalled, but its reconnect is receiving data — ${STALL_REFILL_GRACE_MS / 1000}s more to show a picture")
                recovered = withTimeoutOrNull(STALL_REFILL_GRACE_MS) {
                    engine.state.first { it != LivePreviewEngine.State.LOADING }
                }
                if (!stillOurs()) return
            }
            if (recovered == LivePreviewEngine.State.PLAYING) continue // it came back — keep watching
            if (recovered == LivePreviewEngine.State.IDLE) return
            yield() // let onPlayerError finish assigning the detail (see the ERROR branch above)
            val reason = if (left == LivePreviewEngine.State.ERROR || recovered != null) {
                "ExoPlayer gave up mid-stream: ${engine.errorInfo.value?.raw ?: engine.error.value}"
            } else {
                "played, then stalled for ${STALL_HANDOFF_MS / 1000}s without recovering"
            }
            handOver(reason)
            // Handed over, but with nowhere to go ExoPlayer kept the channel and is still reconnecting.
            // Keep watching for one outcome the ladder can still answer: the stream's content turning
            // out unplayable, which makes the other format worth the attempt a fresh tune will make.
            if (!stillOurs() || !engine.stillReconnecting) return
            val settled = engine.state.first { it != LivePreviewEngine.State.LOADING }
            if (!stillOurs()) return
            if (settled == LivePreviewEngine.State.PLAYING) continue
            if (settled == LivePreviewEngine.State.ERROR && engine.contentBroken) {
                yield() // see the ERROR branch above
                handOver("ExoPlayer can't play this stream's content: ${engine.errorInfo.value?.raw ?: engine.error.value}")
            }
            return
        }
    }

    companion object {
        /**
         * How long a channel may take to show its first frame, *on top of* any requested pre-buffer.
         * Past this it is not slow, it is stuck.
         *
         * Was 25s while a channel could buffer for ever without starting; the engine now calls that in
         * about four seconds and fails the load ([LivePreviewEngine]'s open watchdog), so the only
         * thing left to wait for is a genuinely slow panel. Still not 5s: a 4K channel on a distant
         * panel legitimately spends several seconds on the first segment plus decoder setup, and
         * bouncing those off a premature fallback costs more than the extra seconds save.
         */
        const val OPEN_TIMEOUT_MS = 12_000L

        /**
         * How long a channel that HAS played may stay stalled before it goes to the other engine.
         *
         * DERIVED from the engine's own death verdict rather than chosen independently. The two
         * numbers had drifted badly apart: this was a flat 30s while the engine calls a stalled feed
         * dead at 12s and reconnects at 13.5s, so the handoff sat through two of the engine's own
         * reconnect attempts — fifteen seconds of frozen picture spent waiting for a recovery that had
         * already been tried and failed.
         *
         * The grace on top is one reconnect's worth: the engine's first retry gets a fair chance to
         * actually open before the channel is handed to the ladder's next rung. Sitting through a
         * SECOND one is what this no longer does.
         */
        val STALL_HANDOFF_MS = LivePreviewEngine.DEATH_VERDICT_MS + STALL_HANDOFF_GRACE_MS

        /**
         * Grace on top of the engine's own verdict: room for the engine's first reconnect to open, not
         * for a second one to be attempted.
         */
        private const val STALL_HANDOFF_GRACE_MS = 2_000L

        /**
         * Extra time for a reconnect that is already receiving data when [STALL_HANDOFF_MS] runs out.
         * Only then: a channel with nothing arriving is handed over at [STALL_HANDOFF_MS] as before.
         *
         * Measured on a 4K raw-TS channel with the upstream link pulled for 15s, the first reconnect
         * needs ~4s to show a picture: rebuild the source (~0.8s), the panel's redirect + first byte
         * (~1.3s), then refill to the restart threshold (~1.3s). The handoff landed 0.6s before the
         * picture came back, mid-refill, so a channel that recovered by itself was reported as failed.
         */
        private const val STALL_REFILL_GRACE_MS = 3_000L

        /** Let the track list settle after the first frame before judging the audio. */
        private const val TRACK_SETTLE_MS = 300L

        /** A flapping stream must not fill the log with the same line. */
        private const val STALL_LOG_THROTTLE_MS = 5_000L
    }
}

/** One-shot gate for a watchdog's opening handover: concurrent side-effect and ERROR watchers must
 *  produce a single controller decision, never two terminal events for the same tune. */
internal class HandoverGate {
    private val fired = java.util.concurrent.atomic.AtomicBoolean(false)

    suspend fun once(action: suspend () -> Unit) {
        if (fired.compareAndSet(false, true)) action()
    }
}
