package tv.own.owntv.core.sync

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * UTC date helpers over epoch days, standing in for `java.time.LocalDate` (API 26+) on
 * Android 7 (API 24/25, no desugaring). An epoch day is the count of whole days since the
 * epoch — `System.currentTimeMillis() / 86_400_000` IS today's date in UTC, and guide day N
 * is `today + N`.
 */
internal object UtcDates {
    private const val MILLIS_PER_DAY = 86_400_000L

    /**
     * RuTube's broadcast day starts at 04:00 UTC (07:00 MSK), not at UTC midnight: a
     * `programDate=2026-12-02` grid spans 07:00 MSK on Dec 2 → 07:00 MSK on Dec 3. Measuring with UTC
     * keeps this independent of the device's timezone — only the provider's wall clock matters.
     */
    private const val PROVIDER_DAY_START_MS = 4L * 60 * 60 * 1000

    /**
     * One UTC [GregorianCalendar] per thread, borrowed by [iso] and [RutubeParser.parseIsoMillis]
     * instead of a fresh allocation on every parse (the brief feed is re-parsed on every auto-refresh,
     * and each calendar allocates its field array and resolves the zone). A Calendar is mutable and
     * not thread-safe, so the singleton is per-thread; every borrow starts from [Calendar.clear], so
     * no state travels between calls — a parse that threw mid-way leaves nothing behind either.
     * Non-lenient: Feb 31 and friends must fail, not roll over.
     */
    private val calendarPool = object : ThreadLocal<GregorianCalendar>() {
        override fun initialValue(): GregorianCalendar =
            GregorianCalendar(TimeZone.getTimeZone("UTC")).apply { isLenient = false }
    }

    /** The current thread's calendar, freshly cleared and ready for [Calendar.set]. */
    fun borrowCalendar(): Calendar = calendarPool.get()!!.apply { clear() }

    /** Today's UTC epoch day. */
    fun today(): Long = System.currentTimeMillis() / MILLIS_PER_DAY

    /**
     * The provider day containing [utcMs] — use this for pangolin's `programDate`, not [today].
     * At 02:00 UTC it is still the previous provider day, because that day runs 04:00 → 04:00 UTC.
     */
    fun providerDay(utcMs: Long): Long = (utcMs - PROVIDER_DAY_START_MS) / MILLIS_PER_DAY

    /**
     * First day to fetch when filling the guide: one provider day before the current one. That
     * preceding day still covers the early hours until 04:00 UTC, while the current one starts
     * then; asking both removes the old 03:00–07:00 MSK hole.
     */
    fun providerSyncAnchor(utcMs: Long): Long = providerDay(utcMs) - 1

    /** "yyyy-MM-dd" for a UTC epoch day — the shape pangolin's `programDate` parameter wants. */
    fun iso(epochDay: Long): String {
        val cal = borrowCalendar()
        cal.timeInMillis = epochDay * MILLIS_PER_DAY
        return String.format(
            Locale.ROOT,
            "%04d-%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )
    }
}
