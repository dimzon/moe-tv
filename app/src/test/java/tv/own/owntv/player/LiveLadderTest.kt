package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The whole-tune clock and ownership token for one live tune.
 *
 * RuTube has a single ExoPlayer attempt per tune, so only the budget ("Give up after") and the
 * ownership gate remain. These tests pin the properties the controller relies on:
 *  - a fresh tune starts a fresh budget;
 *  - the clock never expires an unbounded tune;
 *  - a wait the app asked for (a provider back-off) is given back to the budget;
 *  - a late failure from a superseded tune cannot act on the current one.
 */
class LiveLadderTest {

    private fun armed(url: String = "rutube://abc", budgetMs: Long = 30_000L, nowMs: Long = 1_000L) =
        LiveLadder().also { it.arm(url, budgetMs, nowMs) }

    @Test
    fun `a tune inside its budget has not expired`() {
        val ladder = armed()
        assertEquals("rutube://abc", ladder.url)
        assertEquals(31_000L, ladder.deadlineAt())
        assertFalse(ladder.expired(1_000L))
        assertFalse(ladder.expired(30_999L))
    }

    @Test
    fun `a tune expires at its deadline and stays expired`() {
        val ladder = armed()
        assertTrue(ladder.expired(31_000L))
        assertTrue(ladder.expired(35_000L))
    }

    @Test
    fun `an unbounded tune never expires`() {
        val ladder = armed(budgetMs = LiveLadder.NO_BUDGET)
        assertNull(ladder.deadlineAt())
        assertFalse(ladder.expired(Long.MAX_VALUE))
    }

    @Test
    fun `a wait the app asked for is given back to the budget`() {
        val ladder = armed()
        ladder.postponeDeadline(60_000L)
        assertEquals(91_000L, ladder.deadlineAt())
        assertFalse(ladder.expired(60_000L))
        assertTrue(ladder.expired(91_000L))
    }

    @Test
    fun `postponing an unbounded tune keeps it unbounded`() {
        val ladder = armed(budgetMs = LiveLadder.NO_BUDGET)
        ladder.postponeDeadline(60_000L)
        assertNull(ladder.deadlineAt())
    }

    @Test
    fun `a restarted deadline gives the tune a fresh budget from now`() {
        val ladder = armed()
        assertTrue(ladder.expired(300_000L))
        ladder.restartDeadline(nowMs = 300_000L, budgetMs = 30_000L)
        assertFalse(ladder.expired(300_000L))
        assertEquals(330_000L, ladder.deadlineAt())
        assertTrue(ladder.expired(330_000L))
    }

    @Test
    fun `re-arming starts a fresh budget`() {
        val ladder = armed()
        assertTrue(ladder.expired(40_000L))
        ladder.arm("rutube://abc", budgetMs = 30_000L, nowMs = 40_000L)
        assertFalse(ladder.expired(40_000L))
        assertEquals(70_000L, ladder.deadlineAt())
    }

    @Test
    fun `a newer tune owns the ladder, so a late failure from the old one cannot act on it`() {
        val ladder = armed("rutube://first")
        assertTrue(ladder.owns("rutube://first"))
        ladder.arm("rutube://second", budgetMs = 30_000L, nowMs = 2_000L)
        assertFalse(ladder.owns("rutube://first"))
        assertTrue(ladder.owns("rutube://second"))
        assertEquals("rutube://second", ladder.url)
    }
}
