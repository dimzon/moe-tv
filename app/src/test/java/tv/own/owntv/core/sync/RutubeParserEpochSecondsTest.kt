package tv.own.owntv.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The two timezone-less feeds carry epoch seconds; a unit slip must never reach the guide. */
class RutubeParserEpochSecondsTest {

    @Test
    fun parsesNumericSeconds() {
        val programme = RutubeParser.parsePangolinDay(pangolin(1_796_184_000, 1_796_185_800)).single()

        assertEquals(1_796_184_000_000L, programme.startUtcMillis)
        assertEquals(1_796_185_800_000L, programme.endUtcMillis)
    }

    @Test
    fun parsesStringSecondsWithFraction() {
        val programme = RutubeParser.parsePangolinDay(
            pangolin("\"1796184000.0\"", "\"1796185800.0\""),
        ).single()

        assertEquals(1_796_184_000_000L, programme.startUtcMillis)
    }

    @Test
    fun normalisesMillisecondValues() {
        // If a producer switches units, keep the true instant instead of moving the row ~55,000 years ahead.
        val programme = RutubeParser.parsePangolinDay(
            pangolin(1_796_184_000_000L, 1_796_185_800_000L),
        ).single()

        assertEquals(1_796_184_000_000L, programme.startUtcMillis)
    }

    @Test
    fun rejectsValuesOutsideThePlausibleRange() {
        val stop = 1_796_185_800L
        assertTrue(runCatching { RutubeParser.parsePangolinDay(pangolin(9_999_999_999_999_999L, stop)) }.isFailure)
        assertTrue(runCatching { RutubeParser.parsePangolinDay(pangolin(-1L, stop)) }.isFailure)
        assertTrue(runCatching { RutubeParser.parsePangolinDay(pangolin("\"not-a-number\"", stop.toString())) }.isFailure)
    }

    @Test
    fun parsesTheRegionalBriefOffset() {
        // One real channel publishes +07:00; the offset is explicit and must be applied per row.
        assertEquals(1_796_182_200_000L, RutubeParser.parseIsoMillis("2026-12-02T10:30:00+07:00"))
    }

    private fun pangolin(start: Any, stop: Any = start): String =
        """{"result":{"schedule":{"2026-12-02":[{"title":"P","start":$start,"stop":$stop}]}}}"""
}
