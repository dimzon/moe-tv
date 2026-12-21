package tv.own.owntv.player

/**
 * The whole-tune clock and ownership token for one live tune.
 *
 * RuTube has a single ExoPlayer attempt per tune: the URL is minted by the resolver (no alternate
 * `.ts`/`.m3u8` endpoint to swap to), so the old format-rung ladder is gone. What remains is what
 * still decides anything — how long a tune may take to show a picture ("Give up after") and whether
 * this tune still owns the channel (a newer tune arms the ladder for its own URL).
 */
class LiveLadder {

    /** The stream URL this ladder was armed for; a newer tune of another channel supersedes it. */
    var url: String? = null
        private set

    /** When this tune runs out of time, or null when it has no budget. */
    private var deadlineAtMs: Long? = null

    /**
     * Reset the clock for a fresh tune of [streamUrl].
     *
     * [budgetMs] is the whole-tune budget; [NO_BUDGET] leaves the tune unbounded. The clock runs from
     * [nowMs].
     */
    fun arm(
        streamUrl: String,
        budgetMs: Long = NO_BUDGET,
        nowMs: Long = 0L,
    ) {
        url = streamUrl
        deadlineAtMs = if (budgetMs <= NO_BUDGET) null else nowMs + budgetMs
    }

    /** False once a newer tune owns the ladder, so a late failure from the old one cannot act on it. */
    fun owns(streamUrl: String): Boolean = url == streamUrl

    /** True once this tune has spent its whole budget. */
    fun expired(nowMs: Long): Boolean = deadlineAtMs?.let { nowMs >= it } == true

    /** The moment this tune runs out, on the caller's clock, or null when it is unbounded. Re-read
     *  rather than cached by the caller's timer, so a [postponeDeadline] moves the alarm with it. */
    fun deadlineAt(): Long? = deadlineAtMs

    /**
     * Give the tune [byMs] more time, because the wait that just happened was one OwnTV asked for.
     *
     * The case this exists for is a provider back-off: an HTTP 429 with a `Retry-After` asks the app
     * to wait, and the engine is counting it down behind the spinner. Charging that wait to the budget
     * would abandon a perfectly good channel over a delay the app itself agreed to.
     */
    fun postponeDeadline(byMs: Long) {
        deadlineAtMs = deadlineAtMs?.plus(byMs)
    }

    /**
     * Give the tune a fresh [budgetMs] from [nowMs] (none when it has no budget). For a channel that DID
     * open and later turned out unplayable: the budget bounds how long a tune may take to show a
     * picture, and this one did.
     */
    fun restartDeadline(nowMs: Long, budgetMs: Long) {
        deadlineAtMs = if (budgetMs <= NO_BUDGET) null else nowMs + budgetMs
    }

    companion object {
        /** An unbounded tune — nothing bounds how long it may take to open. */
        const val NO_BUDGET = 0L

        /** Settings → "Give up on a channel after", in seconds. Declared in core, because the settings store has
         *  to know the default before any engine exists. */
        const val DEFAULT_BUDGET_SECS = tv.own.owntv.core.player.PlaybackDefaults.LIVE_TUNE_BUDGET_SECS

        /** The values offered in Settings; 0 is "Never", the unbounded behaviour that shipped before. */
        val BUDGET_CHOICES_SECS = listOf(15, 30, 60, 0)
    }
}
