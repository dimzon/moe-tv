package tv.own.myowntv.features.shell.components

/**
 * "Double Back to exit" — SmartRuTube's `DoubleBackManager2` scheme, kept Android-free so it can be
 * unit-tested: the first Back arms the exit and the caller shows the "press Back again" toast; a
 * second Back within [WINDOW_MS] exits. A press after the window has expired simply re-arms.
 *
 * Times are uptime-clock milliseconds ([android.os.SystemClock.uptimeMillis] at the call site),
 * monotonic, so a plain subtraction bounds the window.
 */
class DoubleBackExit(private val windowMs: Long = WINDOW_MS) {

    /** Uptime of the arming press, or 0 while disarmed (uptime is always > 0 once the device booted). */
    private var armedAtMs = 0L

    /** Register a Back press at [nowMs]; true when it completes the double press and the app should exit. */
    fun onBack(nowMs: Long): Boolean {
        val completes = armedAtMs != 0L && nowMs - armedAtMs in 0..windowMs
        armedAtMs = nowMs
        return completes
    }

    /** Forget any arming press (the setting was turned off, or focus left the main menu). */
    fun reset() {
        armedAtMs = 0L
    }

    companion object {
        /** SmartRuTube's window: the second Back must land within five seconds of the first. */
        const val WINDOW_MS = 5_000L
    }
}
