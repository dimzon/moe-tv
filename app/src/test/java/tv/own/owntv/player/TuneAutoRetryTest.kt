package tv.own.owntv.player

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
}
