package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RebufferFlapPolicyTest {

    @Test
    fun `the reported OTC burst keeps advancing and is not a terminal flap`() {
        val decision = RebufferFlapPolicy.evaluate(
            nowMs = 633L,
            positionMs = 597L,
            windowStartMs = 1L,
            transitionCount = RebufferFlapPolicy.LIMIT,
            windowStartPosMs = 0L,
        )

        assertEquals(506L, decision.requiredProgressMs)
        assertFalse(decision.starved)
    }

    @Test
    fun `a real micro-freeze with almost no position progress is terminal`() {
        val decision = RebufferFlapPolicy.evaluate(
            nowMs = 632L,
            positionMs = 25L,
            windowStartMs = 1L,
            transitionCount = RebufferFlapPolicy.LIMIT,
            windowStartPosMs = 100L,
        )

        assertTrue(decision.starved)
    }

    @Test
    fun `the eighty percent boundary passes and one millisecond below fails`() {
        val passing = RebufferFlapPolicy.evaluate(1_000L, 800L, 1L, RebufferFlapPolicy.LIMIT, 0L)
        val failing = RebufferFlapPolicy.evaluate(1_000L, 799L, 1L, RebufferFlapPolicy.LIMIT, 0L)

        assertFalse(passing.starved)
        assertTrue(failing.starved)
    }

    @Test
    fun `fewer than twelve transitions only accumulate`() {
        val decision = RebufferFlapPolicy.evaluate(500L, 0L, 1L, RebufferFlapPolicy.LIMIT - 1, 100L)

        assertFalse(decision.windowExpired)
        assertFalse(decision.starved)
    }

    @Test
    fun `an expired window starts over instead of judging stale progress`() {
        val decision = RebufferFlapPolicy.evaluate(
            nowMs = RebufferFlapPolicy.WINDOW_MS + 2L,
            positionMs = 0L,
            windowStartMs = 1L,
            transitionCount = RebufferFlapPolicy.LIMIT,
            windowStartPosMs = 100L,
        )

        assertTrue(decision.windowExpired)
        assertFalse(decision.starved)
    }

    @Test
    fun `required progress rounds up for fractional milliseconds`() {
        assertEquals(1L, RebufferFlapPolicy.requiredProgressMs(1L))
        assertEquals(5L, RebufferFlapPolicy.requiredProgressMs(6L))
        assertEquals(506L, RebufferFlapPolicy.requiredProgressMs(632L))
    }

    @Test
    fun `a multi-second rewind is not a terminal flap`() {
        // The reported channel: 12 flaps in 3178 ms, position went back 6.5 s, 17 s buffered. The feed
        // replays the same fragment a few times and then carries on — other players do the same thing.
        val decision = RebufferFlapPolicy.evaluate(
            nowMs = 3_179L,
            positionMs = -6_574L,
            windowStartMs = 1L,
            transitionCount = RebufferFlapPolicy.LIMIT,
            windowStartPosMs = 0L,
        )

        assertTrue(decision.rewound)
        assertFalse(decision.starved)
        assertEquals(2_543L, decision.requiredProgressMs)
    }

    @Test
    fun `small position jitter is still judged as starvation`() {
        val decision = RebufferFlapPolicy.evaluate(1_000L, -75L, 1L, RebufferFlapPolicy.LIMIT, 100L)

        assertFalse(decision.rewound)
        assertTrue(decision.starved)
    }

    @Test
    fun `a frozen renderer with a full buffer is a decoder stall, not a starved feed`() {
        val decision = RebufferFlapPolicy.evaluate(
            nowMs = 3_179L,
            positionMs = 0L,
            windowStartMs = 1L,
            transitionCount = RebufferFlapPolicy.LIMIT,
            windowStartPosMs = 0L,
        )

        assertTrue(decision.starved)
        assertFalse(decision.rewound)
        assertTrue(RebufferFlapPolicy.rendererStalled(17_079L, decision.requiredProgressMs))
    }

    @Test
    fun `a starved burst without a full buffer is still a feed failure`() {
        val decision = RebufferFlapPolicy.evaluate(1_000L, 0L, 1L, RebufferFlapPolicy.LIMIT, 0L)

        assertTrue(decision.starved)
        assertFalse(RebufferFlapPolicy.rendererStalled(500L, decision.requiredProgressMs))
        assertFalse(RebufferFlapPolicy.rendererStalled(-1L, decision.requiredProgressMs))
    }

    @Test
    fun `the rewind threshold rejects jitter but accepts a one second jump`() {
        val jitter = RebufferFlapPolicy.evaluate(1_000L, -999L, 1L, RebufferFlapPolicy.LIMIT, 0L)
        val rewind = RebufferFlapPolicy.evaluate(1_000L, -1_000L, 1L, RebufferFlapPolicy.LIMIT, 0L)

        assertFalse(jitter.rewound)
        assertTrue(jitter.starved)
        assertTrue(rewind.rewound)
        assertFalse(rewind.starved)
    }

    @Test
    fun `renderer stall needs both the feed threshold and two seconds of media`() {
        assertTrue(RebufferFlapPolicy.rendererStalled(2_000L, 1_000L))
        assertFalse(RebufferFlapPolicy.rendererStalled(1_999L, 1_000L))
        assertFalse(RebufferFlapPolicy.rendererStalled(3_000L, 3_001L))
    }
}
