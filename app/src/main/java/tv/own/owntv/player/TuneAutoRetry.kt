package tv.own.owntv.player

/**
 * One automatic re-tune of the channel a user is waiting on — the same thing a viewer does by
 * hand when they zap to the neighbour and straight back: a fresh `play/options` resolve, a fresh
 * `engine.play` and a new attempt at the first frame.
 *
 * The forum report behind it: on random channels a tune fails to open while the very next tune of
 * the same channel plays, independent of app version and install freshness. The logs show the two
 * shapes that matches: a transient `RuTube play/options NETWORK` refusal, and an open that buffers
 * or waits with no first frame (never opened in 12 s / buffered but never started). Both clear on
 * the next tune, which mints a fresh URL and starts the engine from scratch.
 *
 * Bounded twice so it can never spin: at most once per user-initiated tune ([alreadyRetried]), and
 * only inside the tune's existing "Give up after" budget ([budgetExpired]) — the alarm stays armed,
 * so the total wait is unchanged. Opening failures only: a channel that has already shown a
 * picture, or whose content was proven unplayable, gets no retry from here.
 */
internal object TuneAutoRetry {
    /** Pause before the fresh resolve after `play/options` answered NETWORK: the failures come in
     *  short bursts (a few seconds), and an immediate retry lands inside the same burst. */
    const val RESOLVE_PAUSE_MS = 1_200L

    /**
     * How long an automatic startup/restore tune waits for the network when "Give up after" is Never.
     * A television that just woke from standby or finished booting can spend many seconds bringing
     * Wi-Fi/DHCP/validation up; showing the error at 1.2 s made the viewer press OK every time.
     */
    const val AUTO_START_NETWORK_GRACE_MS = 30_000L

    /** Poll interval while an automatic startup tune waits for the TV's network to return. */
    const val AUTO_START_NETWORK_POLL_MS = 500L

    private const val AUTO_START_RETRY_BASE_MS = 1_000L
    private const val AUTO_START_RETRY_MAX_MS = 4_000L

    /** Wait budget for an automatic startup/restore tune: the tune budget, or a bounded grace when
     *  the user chose "Never" so a TV that never gets a network still ends on an honest error. */
    fun autoStartWaitMs(budgetMs: Long): Long =
        if (budgetMs > 0L) budgetMs else AUTO_START_NETWORK_GRACE_MS

    /** Widening delay between automatic startup resolves once the network is already reported up
     *  (a provider-side NETWORK burst), capped so the remaining tune budget is still used. */
    fun autoStartRetryDelayMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 2)
        return (AUTO_START_RETRY_BASE_MS shl shift).coerceAtMost(AUTO_START_RETRY_MAX_MS)
    }

    enum class Trigger { RESOLVE_NETWORK, OPEN_FAILED }

    fun shouldRetry(
        trigger: Trigger,
        alreadyRetried: Boolean,
        budgetExpired: Boolean,
        current: Boolean,
        playedThisTune: Boolean = false,
        contentBroken: Boolean = false,
    ): Boolean {
        if (alreadyRetried || budgetExpired || !current) return false
        return when (trigger) {
            // At resolve stage the engine still holds whatever the previous channel left, so its
            // played/content flags describe another tune and are deliberately not consulted here.
            Trigger.RESOLVE_NETWORK -> true
            Trigger.OPEN_FAILED -> !playedThisTune && !contentBroken
        }
    }
}
