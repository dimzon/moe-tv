package tv.own.myowntv.features.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/** A local day is not 24 hours on every date: the guide's day steps must follow the calendar. */
class LocalDayArithmeticTest {

    private val originalZone = TimeZone.getDefault()

    @Test
    fun addLocalDaysFollowsTheCalendarAcrossDst() {
        try {
            // Helsinki skips an hour on 2026-03-29: local midnight to midnight is 23 hours.
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Helsinki"))
            val midnight = utc(2026, 3, 28, 22, 0) // 2026-03-29 00:00 EET

            val next = addLocalDays(midnight, 1)

            assertEquals(midnight + 23 * 3_600_000L, next)
            val calendar = GregorianCalendar(TimeZone.getDefault()).apply { timeInMillis = next }
            assertEquals(30, calendar.get(Calendar.DAY_OF_MONTH))
            assertEquals(0, calendar.get(Calendar.HOUR_OF_DAY))
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    @Test
    fun atTimeOfDayUsesTheTargetDatesClock() {
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Helsinki"))
            val targetMidnight = localMidnight(utc(2026, 3, 29, 12, 0))
            val now = utc(2026, 3, 25, 9, 7) // 11:07 EET on another day

            val jumped = atTimeOfDay(targetMidnight, now)

            val calendar = GregorianCalendar(TimeZone.getDefault()).apply { timeInMillis = jumped }
            assertEquals(29, calendar.get(Calendar.DAY_OF_MONTH))
            // 09:07 UTC is 11:07 EET; the picker preserves the viewer's wall-clock time.
            assertEquals(11, calendar.get(Calendar.HOUR_OF_DAY))
            assertEquals(7, calendar.get(Calendar.MINUTE))
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    @Test
    fun pooledCalendarFollowsDeviceTimezoneChanges() {
        try {
            val instant = utc(2026, 3, 29, 12, 0)
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val utcMidnight = localMidnight(instant)
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Helsinki"))
            val helsinkiMidnight = localMidnight(instant)

            assertTrue(utcMidnight != helsinkiMidnight)
            assertEquals(0, GregorianCalendar(TimeZone.getTimeZone("UTC")).apply { timeInMillis = utcMidnight }.get(Calendar.HOUR_OF_DAY))
            assertEquals(0, GregorianCalendar(TimeZone.getTimeZone("Europe/Helsinki")).apply { timeInMillis = helsinkiMidnight }.get(Calendar.HOUR_OF_DAY))
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    private fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
        }.timeInMillis
}
