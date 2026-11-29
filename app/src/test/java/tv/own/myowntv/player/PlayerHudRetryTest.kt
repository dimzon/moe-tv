package tv.own.myowntv.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerHudRetryTest {

    @Test
    fun `live retry re-runs the tune instead of replaying a missing engine URL`() {
        val events = mutableListOf<String>()

        runPlaybackRetry(
            onRetry = { events += "retune" },
            // This is what engine.retry() effectively does after a provider-resolution failure.
            engineRetry = { error("no URL to retry") },
        )

        assertEquals(listOf("retune"), events)
    }

    @Test
    fun `engine without a tune callback keeps its own retry`() {
        var engineRetries = 0

        runPlaybackRetry(onRetry = null, engineRetry = { engineRetries++ })

        assertEquals(1, engineRetries)
    }

    @Test
    fun `tune callback is used exactly once per press`() {
        var tuneRetries = 0
        var engineRetries = 0
        val retry = { runPlaybackRetry(onRetry = { tuneRetries++ }, engineRetry = { engineRetries++ }) }

        retry()
        retry()

        assertEquals(2, tuneRetries)
        assertEquals(0, engineRetries)
    }
}
