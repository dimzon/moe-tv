package tv.own.owntv.core.sync

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.GregorianCalendar
import java.util.TimeZone

/** The epoch-day helpers standing in for `java.time.LocalDate` on Android 7 (API 24/25). */
class UtcDatesTest {

    @Test
    fun isoFormatsKnownAnchors() {
        // 2026-11-14T00:00:00Z = 1_794_614_400 s = epoch day 20_771.
        assertEquals("2026-11-14", UtcDates.iso(20_771))
        assertEquals("2026-11-15", UtcDates.iso(20_772))
        assertEquals("2026-01-01", UtcDates.iso(20_454))
        assertEquals("1970-01-01", UtcDates.iso(0))
    }

    @Test
    fun isoCrossesLeapDay() {
        // 2024-02-29T00:00:00Z = 1_709_164_800 s = epoch day 19_782.
        assertEquals("2024-02-29", UtcDates.iso(19_782))
    }

    @Test
    fun todayMatchesTheEpochDayDefinition() {
        assertEquals(System.currentTimeMillis() / 86_400_000L, UtcDates.today())
    }

    @Test
    fun providerDayStartsAtFourUtc() {
        // pangolin's day runs 04:00 UTC → 04:00 UTC, not UTC midnight.
        assertEquals("2026-11-30", UtcDates.iso(UtcDates.providerDay(utc(2026, 12, 1, 3, 59))))
        assertEquals("2026-12-01", UtcDates.iso(UtcDates.providerDay(utc(2026, 12, 1, 4, 0))))
        assertEquals("2026-12-01", UtcDates.iso(UtcDates.providerDay(utc(2026, 12, 2, 2, 0))))
        assertEquals("2026-12-02", UtcDates.iso(UtcDates.providerDay(utc(2026, 12, 2, 4, 0))))
    }

    @Test
    fun providerSyncAnchorStartsOneDayEarlier() {
        // At 02:00 UTC the current provider grid is still Dec 1, so fetching starts on Nov 30.
        assertEquals("2026-11-30", UtcDates.iso(UtcDates.providerSyncAnchor(utc(2026, 12, 2, 2, 0))))
    }

    private fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
        }.timeInMillis
}
