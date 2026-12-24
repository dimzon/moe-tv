package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.TuneAutoRetry.Trigger

class TuneAutoRetryTest {

    @Test
    fun `a channel that failed to open earns one fresh retune inside the budget`() {
        // The forum report: a channel fails to open, zapping to the neighbour and back plays it.
        assertTrue(
            TuneAutoRetry.shouldRetry(
                trigger = Trigger.OPEN_FAILED,
                alreadyRetried = false,
                budgetExpired = false,
                current = true,
                playedThisTune = false,
                contentBroken = false,
            ),
        )
    }

    @Test
    fun `the retune is spent once per tune`() {
        assertFalse(
            TuneAutoRetry.shouldRetry(
                trigger = Trigger.OPEN_FAILED,
                alreadyRetried = true,
                budgetExpired = false,
                current = true,
            ),
        )
    }

    @Test
    fun `no retune once the give-up budget is spent or the tune was superseded`() {
        assertFalse(TuneAutoRetry.shouldRetry(Trigger.OPEN_FAILED, alreadyRetried = false, budgetExpired = true, current = true))
        assertFalse(TuneAutoRetry.shouldRetry(Trigger.OPEN_FAILED, alreadyRetried = false, budgetExpired = false, current = false))
    }

    @Test
    fun `no retune after the channel played or its content was proven unplayable`() {
        assertFalse(
            TuneAutoRetry.shouldRetry(
                trigger = Trigger.OPEN_FAILED,
                alreadyRetried = false,
                budgetExpired = false,
                current = true,
                playedThisTune = true,
            ),
        )
        assertFalse(
            TuneAutoRetry.shouldRetry(
                trigger = Trigger.OPEN_FAILED,
                alreadyRetried = false,
                budgetExpired = false,
                current = true,
                contentBroken = true,
            ),
        )
    }

    @Test
    fun `a transient resolve NETWORK answer gets one retune regardless of the old tune state`() {
        // At resolve stage the engine still holds the previous channel — its played/content flags
        // describe another tune and must not block the retry.
        assertTrue(
            TuneAutoRetry.shouldRetry(
                trigger = Trigger.RESOLVE_NETWORK,
                alreadyRetried = false,
                budgetExpired = false,
                current = true,
                playedThisTune = true,
                contentBroken = true,
            ),
        )
        assertFalse(TuneAutoRetry.shouldRetry(Trigger.RESOLVE_NETWORK, alreadyRetried = true, budgetExpired = false, current = true))
        assertFalse(TuneAutoRetry.shouldRetry(Trigger.RESOLVE_NETWORK, alreadyRetried = false, budgetExpired = true, current = true))
        assertFalse(TuneAutoRetry.shouldRetry(Trigger.RESOLVE_NETWORK, alreadyRetried = false, budgetExpired = false, current = false))
    }

    @Test
    fun `an automatic startup tune waits out its budget or a bounded grace when never`() {
        assertEquals(30_000L, TuneAutoRetry.autoStartWaitMs(0L))
        assertEquals(15_000L, TuneAutoRetry.autoStartWaitMs(15_000L))
    }

    @Test
    fun `automatic startup retries widen and stay capped`() {
        assertEquals(1_000L, TuneAutoRetry.autoStartRetryDelayMs(0))
        assertEquals(1_000L, TuneAutoRetry.autoStartRetryDelayMs(1))
        assertEquals(2_000L, TuneAutoRetry.autoStartRetryDelayMs(2))
        assertEquals(4_000L, TuneAutoRetry.autoStartRetryDelayMs(3))
        assertEquals(4_000L, TuneAutoRetry.autoStartRetryDelayMs(12))
    }
}
