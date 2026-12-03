package tv.own.owntv.core.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity

/**
 * EPG time offset — switched off: EPG and streams come from the same source and are synchronized,
 * so every shift counts as 0. The stored per-channel overrides are kept on disk but no longer read,
 * and the query-window math stays an identity at 0.
 */
class EpgShiftTest {

    private val channel = ChannelEntity( name = "CBS West", remoteId = "1234",
    )
    private val key = CustomizeKeys.channel(channel)

    private fun programme(startMs: Long, stopMs: Long) = EpgProgrammeEntity(
        epgChannelId = "cbs", startMs = startMs, stopMs = stopMs, title = "News",
    )

    /** A stored per-channel override is ignored: the guide always follows the global shift (0). */
    @Test
    fun perChannelOverridesAreIgnored() {
        val cust = SectionCustomizations(epgShifts = mapOf(key to "-180"))
        assertEquals(60, EpgShift.minutesFor(cust, channel, globalMinutes = 60))
        assertEquals(0, EpgShift.minutesFor(cust, channel, globalMinutes = 0))
    }

    @Test
    fun programmesMoveByTheShiftAndQueriesMoveTheOtherWay() {
        val p = programme(1_000_000L, 1_003_600_000L)
        val shifted = EpgShift.apply(p, 180)
        assertEquals(1_000_000L + 180 * 60_000L, shifted.startMs)
        assertEquals(1_003_600_000L + 180 * 60_000L, shifted.stopMs)
        // A display instant maps back to the stored (feed) clock for the DB query.
        assertEquals(1_000_000L, EpgShift.toStored(1_000_000L + 180 * 60_000L, 180))
    }

    /** No shift must not allocate — every guide row goes through this on the normal path. */
    @Test
    fun zeroShiftReturnsTheSameInstances() {
        val list = listOf(programme(0, 60_000))
        assertSame(list, EpgShift.apply(list, 0))
        assertSame(list[0], EpgShift.apply(list[0], 0))
        assertEquals(500L, EpgShift.toStored(500L, 0))
    }

}
