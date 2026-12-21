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
