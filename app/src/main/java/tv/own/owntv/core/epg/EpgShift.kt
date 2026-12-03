package tv.own.owntv.core.epg

import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity

/**
 * Moves a channel's guide in time.
 *
 * The shift is switched off: EPG and streams come from the same source and are synchronized, so
 * every channel's shift counts as 0. The stored per-channel overrides (`SectionCustomizations.epgShifts`)
 * and the global offset key are kept on disk — no storage change — but are no longer read, and
 * programme times render in the device's own timezone. The query-window math stays: with a 0 shift
 * it is an identity that costs nothing (a guide row goes through it on every read), and the
 * reminders' unshifted source window still flows through it.
 *
 * Sign convention (kept for the math): a positive shift moves a programme LATER.
 */
object EpgShift {

    /** Minutes to move [ch]'s guide by — always [globalMinutes]; the per-channel override is gone. */
    fun minutesFor(cust: SectionCustomizations, ch: ChannelEntity, globalMinutes: Int): Int = globalMinutes

    /**
     * The stored-time instant matching display time [displayMs] — what a query window must be
     * expressed in, since the rows in the database still carry the feed's own (unshifted) times.
     */
    fun toStored(displayMs: Long, minutes: Int): Long =
        if (minutes == 0) displayMs else displayMs - minutes * 60_000L

    /** [p] with its times moved into display time. Returns the same instance when there's no shift. */
    fun apply(p: EpgProgrammeEntity, minutes: Int): EpgProgrammeEntity {
        if (minutes == 0) return p
        val delta = minutes * 60_000L
        return p.copy(startMs = p.startMs + delta, stopMs = p.stopMs + delta)
    }

    /** [apply] over a list. Returns the same list instance when there's no shift (the common case). */
    fun apply(list: List<EpgProgrammeEntity>, minutes: Int): List<EpgProgrammeEntity> =
        if (minutes == 0) list else list.map { apply(it, minutes) }

}
