package tv.own.owntv.player

/**
 * Whether a burst of `READY ↔ BUFFERING` transitions is a real micro-freeze.
 *
 * Transition count alone is not enough: a stream may stutter badly while its playback clock still
 * advances almost in real time. The old absolute 3-second progress threshold therefore killed a
 * measured 632 ms burst that advanced 597 ms. Progress is judged relative to the burst's duration.
 *
 * A multi-second *backwards* jump is different again: some live feeds replay a few seconds of the
 * same fragment before moving on (seen on several channels in other players too). Counting that as
 * "no progress" kills a channel that is merely rewinding and would recover on its own.
 */
internal object RebufferFlapPolicy {
    const val WINDOW_MS = 6_000L
    const val LIMIT = 12
    private const val REQUIRED_PROGRESS_PERCENT = 80
    private const val MIN_RENDERER_STALL_BUFFER_MS = 2_000L
    /** A backwards jump this large is a seek, not jitter in the playback position. */
    private const val REWIND_MS = 1_000L

    data class Decision(
        val windowExpired: Boolean,
        val starved: Boolean,
        val rewound: Boolean,
        val elapsedMs: Long,
        val advancedMs: Long,
        val requiredProgressMs: Long,
    )

    fun requiredProgressMs(elapsedMs: Long): Long {
        val elapsed = elapsedMs.coerceAtLeast(0L)
        // ceil(elapsed * 80 / 100), without floating point on the playback thread.
        return (elapsed * REQUIRED_PROGRESS_PERCENT + 99L) / 100L
    }

    /**
     * Whether a starved burst still has media to play, i.e. the hold-up is the decoder/renderer rather
     * than the feed. A frozen renderer can sit on seconds of buffered media with no position motion at
     * all; another format rung cannot fix that, but a fresh codec and surface may — see the decoder
     * rebuild in [LivePreviewEngine]. The floor is ExoPlayer's default post-rebuffer start threshold:
     * below it a renderer legitimately has nothing to show even though the loader is working.
     */
    fun rendererStalled(bufferedMs: Long, requiredProgressMs: Long): Boolean =
        bufferedMs >= 0 && bufferedMs >= maxOf(requiredProgressMs, MIN_RENDERER_STALL_BUFFER_MS)

    fun evaluate(
        nowMs: Long,
        positionMs: Long,
        windowStartMs: Long,
        transitionCount: Int,
        windowStartPosMs: Long,
    ): Decision {
        val elapsedMs = if (windowStartMs == 0L) WINDOW_MS + 1L else (nowMs - windowStartMs).coerceAtLeast(0L)
        val advancedMs = if (windowStartMs == 0L) 0L else positionMs - windowStartPosMs
        val required = requiredProgressMs(elapsedMs)
        val expired = windowStartMs == 0L || elapsedMs > WINDOW_MS
        val rewound = advancedMs <= -REWIND_MS
        // A rewind replays old media rather than failing to produce new frames. Let it run out: the
        // tune controller's own deadline still ends a feed that rewinds forever, but one that lets go
        // after a few repeats keeps playing.
        val starved = !expired && !rewound && transitionCount >= LIMIT && advancedMs < required
        return Decision(expired, starved, rewound, elapsedMs, advancedMs, required)
    }
}
