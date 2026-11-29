package tv.own.owntv.player

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import tv.own.owntv.core.stalker.ResolvedPlayback
import tv.own.owntv.core.stalker.RuTubeUnavailableException
import tv.own.owntv.core.sync.RutubePlayback
import tv.own.owntv.core.sync.UnavailableReason

class RuTubeResolveRetryTest {

    @Test
    fun `one transient network failure is retried before the error reaches the HUD`() = runTest {
        var calls = 0
        val retries = mutableListOf<Int>()
        val ready = ResolvedPlayback("https://example.test/live.m3u8")

        val result = withRuTubeNetworkRetry(
            isCurrent = { true },
            onRetry = { retries += it },
        ) {
            calls++
            if (calls == 1) throw networkFailure()
            ready
        }

        assertSame(ready, result)
        assertEquals(2, calls)
        assertEquals(listOf(2), retries)
    }

    @Test
    fun `a second network failure is surfaced instead of retrying forever`() = runTest {
        var calls = 0
        val second = networkFailure()

        val failure = runCatching {
            withRuTubeNetworkRetry(
                isCurrent = { true },
                onRetry = {},
            ) {
                calls++
                if (calls == 2) throw second
                throw networkFailure()
            }
        }.exceptionOrNull()

        assertSame(second, failure)
        assertEquals(2, calls)
    }

    @Test
    fun `definitive provider answers are not retried`() = runTest {
        var calls = 0
        val denied = RuTubeUnavailableException(
            RutubePlayback.Unavailable(UnavailableReason.LOGIN_REQUIRED, "subscription"),
        )

        val failure = runCatching {
            withRuTubeNetworkRetry(
                isCurrent = { true },
                onRetry = { error("definitive answers must not retry") },
            ) {
                calls++
                throw denied
            }
        }.exceptionOrNull()

        assertSame(denied, failure)
        assertEquals(1, calls)
    }

    @Test
    fun `zapping away cancels the delayed retry`() = runTest {
        var current = true
        var calls = 0
        val retries = mutableListOf<Int>()

        val result = withRuTubeNetworkRetry(
            isCurrent = { current },
            onRetry = {
                retries += it
                current = false
            },
        ) {
            calls++
            throw networkFailure()
        }

        assertNull(result)
        assertEquals(1, calls)
        assertEquals(listOf(2), retries)
    }

    @Test
    fun `a null provider answer stays null`() = runTest {
        var calls = 0

        val result = withRuTubeNetworkRetry(
            isCurrent = { true },
            onRetry = { error("null is not a network failure") },
        ) {
            calls++
            null
        }

        assertNull(result)
        assertEquals(1, calls)
    }

    private fun networkFailure() = RuTubeUnavailableException(
        RutubePlayback.Unavailable(UnavailableReason.NETWORK, "offline"),
    )
}
