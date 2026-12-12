package tv.own.myowntv.features.shell.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Double Back to exit": arm on the first press (the toast), exit on a second inside the window. */
class DoubleBackExitTest {

    @Test
    fun `first press arms, second inside the window exits`() {
        val exit = DoubleBackExit()
        assertFalse(exit.onBack(nowMs = 1_000))
        assertTrue(exit.onBack(nowMs = 1_000 + DoubleBackExit.WINDOW_MS))
    }

    @Test
    fun `a press after the window re-arms instead of exiting`() {
        val exit = DoubleBackExit()
        assertFalse(exit.onBack(nowMs = 1_000))
        assertFalse(exit.onBack(nowMs = 1_000 + DoubleBackExit.WINDOW_MS + 1))
        assertTrue(exit.onBack(nowMs = 1_000 + DoubleBackExit.WINDOW_MS + 2))
    }

    @Test
    fun `reset disarms a pending double back`() {
        val exit = DoubleBackExit()
        assertFalse(exit.onBack(nowMs = 1_000))
        exit.reset()
        assertFalse(exit.onBack(nowMs = 1_500))
        assertTrue(exit.onBack(nowMs = 2_000))
    }

    @Test
    fun `window is the five seconds SmartRuTube uses`() {
        assertTrue(DoubleBackExit.WINDOW_MS == 5_000L)
    }
}
