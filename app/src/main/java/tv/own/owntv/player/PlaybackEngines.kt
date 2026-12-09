package tv.own.owntv.player

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Every playback engine an app holds, so the app's lifecycle reaches all of them from one call
 * instead of a hand-kept list per app — the list that forgot the Multiview pool on Home, and that
 * never reached the ExoPlayer engines on memory pressure at all.
 *
 * - [onTrimMemory] is for every host: memory pressure means the same thing on a phone and a TV.
 * - [onAppBackgrounded] / [onAppForegrounded] are the **television's** policy — background playback
 *   is unavailable, so Home or the screensaver frees every stream and brings it back after. A
 *   phone plays on with the screen off by design and keeps its own, finer policy; it must not call these.
 *
 * Main thread only, like the engines.
 */
@UnstableApi
class PlaybackEngines(
    /** For the Android 14+ memory poll's system service; usually the application context. */
    private val context: Context,
    private val livePreview: LivePreviewEngine,
    private val pool: LiveEnginePool,
    private val heroPreview: HeroPreviewEngine? = null,
) {

    /** How hard the OS is squeezing, from an `onTrimMemory` level. */
    enum class Pressure { NONE, LOW, CRITICAL }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastCriticalTrimLevel: Int? = null

    init {
        // From Android 14 the RUNNING_* trim levels are no longer delivered, so the only pressure
        // signal left is asking. Polled only while something plays; older Android keeps the callback.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            scope.launch {
                combine(livePreview.isPlaying, pool.inUse) { a, b -> a || b }
                    .distinctUntilChanged()
                    .collectLatest { playing -> if (playing) pollMemory() }
            }
        }
    }

    private suspend fun pollMemory() {
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        val info = ActivityManager.MemoryInfo()
        var applied = Pressure.NONE
        Log.i(TAG, "memory poll on")
        try {
            while (true) {
                am.getMemoryInfo(info)
                val pressure = pressureOf(info.lowMemory, info.availMem, info.threshold)
                // Once per pressure episode: act when it rises, re-arm when it is over.
                if (pressure > applied) {
                    Log.i(TAG, "memory pressure $pressure avail=${info.availMem shr 20}MiB threshold=${info.threshold shr 20}MiB")
                    if (pressure == Pressure.CRITICAL) {
                        LiveDiagnosticsLog.event(
                            "event=memory_pressure source=poll pressure=CRITICAL " +
                                "availMiB=${info.availMem shr 20} thresholdMiB=${info.threshold shr 20} " +
                                "activeAtSignal=${engineActive()}",
                        )
                    }
                    applyPressure(pressure)
                }
                applied = if (pressure == Pressure.NONE) Pressure.NONE else maxOf(applied, pressure)
                delay(MEMORY_POLL_MS)
            }
        } finally {
            Log.i(TAG, "memory poll off")
        }
    }

    /** Forward `Application.onTrimMemory`. Levels that only mean "the UI is hidden" are ignored. */
    fun onTrimMemory(level: Int) {
        val pressure = pressureOf(level)
        if (pressure == Pressure.CRITICAL) {
            if (level != lastCriticalTrimLevel) {
                lastCriticalTrimLevel = level
                LiveDiagnosticsLog.event(
                    "event=memory_pressure source=trim level=$level pressure=CRITICAL " +
                        "activeAtSignal=${engineActive()}",
                )
            }
        } else {
            lastCriticalTrimLevel = null
        }
        applyPressure(pressure)
    }

    private fun engineActive(): Boolean =
        livePreview.state.value != LivePreviewEngine.State.IDLE || pool.inUse.value

    private fun applyPressure(pressure: Pressure) {
        if (pressure != Pressure.CRITICAL) return
        // Every decoder is released now, not left parked until the next tune: the Home hero holds
        // one too, and on a low-end TV a live codec left alive is what takes mediaserver down.
        heroPreview?.stop()
        livePreview.onMemoryPressure()
        pool.onMemoryPressure()
    }

    /** Television: Home / screensaver / another app. Every engine remembers what it had and frees it. */
    fun onAppBackgrounded() {
        livePreview.onAppBackgrounded()
        pool.onAppBackgrounded()
        heroPreview?.stop()
    }

    /** Television: back in front. Paired with [onAppBackgrounded]; a no-op on a fresh launch. */
    fun onAppForegrounded() {
        livePreview.onAppForegrounded()
        pool.onAppForegrounded()
    }

    /**
     * Television: forget what [onAppForegrounded] would bring back, in every engine — the profile gate is
     * about to take the screen, and nothing of the session before it may play again behind it.
     */
    fun discardBackgroundRestore() {
        livePreview.discardBackgroundRestore()
        pool.discardBackgroundRestore()
    }

    companion object {
        /**
         * `RUNNING_CRITICAL` moves the ExoPlayer engines to the low-RAM buffer; `RUNNING_LOW` is
         * watched but has no live action of its own.
         *
         * Only the `RUNNING_*` levels are pressure: they mean the system is short of memory while the
         * app is still on screen, so the decoders it holds are the ones to give back. `UI_HIDDEN`
         * fires on every Home press and is deliberately not pressure. `BACKGROUND`, `MODERATE` and
         * `COMPLETE` all mean the app sits in the background LRU list (the television frees its
         * streams on Home) — treating `COMPLETE` as critical latched the process-wide low-memory
         * policy while the app slept, so the next foreground discarded the pending restore and
         * suppressed auto-preview: the last channel stayed frozen with no error until the user
         * relaunched from Home.
         */
        @Suppress("DEPRECATION") // the RUNNING_* levels are still the only signal on older TV builds
        fun pressureOf(level: Int): Pressure = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> Pressure.CRITICAL
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> Pressure.LOW
            else -> Pressure.NONE
        }

        /**
         * The Android 14+ form, from `ActivityManager.MemoryInfo`: at or below the kill threshold
         * (`lowMemory`) is CRITICAL, within one more threshold of it is LOW — the same two steps the
         * trim levels gave.
         */
        fun pressureOf(lowMemory: Boolean, availMem: Long, threshold: Long): Pressure = when {
            lowMemory || availMem <= threshold -> Pressure.CRITICAL
            availMem <= threshold * 2 -> Pressure.LOW
            else -> Pressure.NONE
        }

        private const val MEMORY_POLL_MS = 5_000L
        private const val TAG = "OwnTV-Memory"
    }
}
