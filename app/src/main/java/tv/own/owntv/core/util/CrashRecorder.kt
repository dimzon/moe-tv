package tv.own.owntv.core.util

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import tv.own.owntv.core.CoreBuildInfo
import tv.own.owntv.core.database.isRecoverableRoomConnectionCrash
import java.io.File
import kotlin.system.exitProcess

/**
 * Keeps the last crash on disk so it survives the process dying.
 *
 * The 4.2.3 Live TV crash took days to find because the only way to see the stack trace was
 * `adb logcat`, and the people hitting it were watching television, not holding a laptop. A crash
 * that leaves no trace behind is a crash that has to be guessed at.
 *
 * This writes the trace to the app's own files directory the moment the process goes down, and
 * [PlaybackErrorLog.export] picks it up on the next launch — so the whole handover is
 * *More → Error log → Export*, and a file in Downloads that can be sent.
 *
 * The trace from a release build is obfuscated: retrace it with the `mapping.txt` of the matching
 * release. Line numbers are kept (`-keepattributes SourceFile,LineNumberTable`), so a retraced
 * trace names the exact line.
 *
 * Three documented exceptions to "every crash dies": a recognized platform crash on the main thread
 * ([isRecoverablePlatformCrash]) is recorded with a `survived:` marker and the main loop is
 * re-entered, Room's connection failures ([isRecoverableRoomConnectionCrash]) end only the
 * affected dispatcher thread, and a system-server failure ([isRecoverableSystemServerCrash]) is
 * survived wherever it lands — the device is rebooting its runtime or has already swallowed its own
 * bug. All of them keep the process running when the failure is not ours: the app is only the
 * bystander.
 */
object CrashRecorder {

    private const val FILE_NAME = "last_crash.txt"

    /**
     * Extra text appended to a recorded crash, supplied by whoever has diagnostics worth keeping —
     * today the player's live diagnostics ring. Core cannot reach into the player, so the player
     * hands its snapshot in here instead; unset, a crash is simply recorded without the extra
     * section. Set it alongside [install], before anything can throw.
     */
    var diagnostics: (() -> String)? = null

    /**
     * Fuse for the platform-crash recovery in [install]: a process survives at most this many
     * recognized platform crashes. Each recovery re-enters the main message loop, nesting one more
     * loop on the main thread's stack — bounded on purpose.
     */
    private const val MAX_PLATFORM_RECOVERIES = 3

    private val platformRecoveries = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Room 2.8.5's closed-connection errors are the aftermath of Android's default corruption
     * handler closing the database (see [DatabaseCorruption]): every query after it fails with
     * `IllegalStateException` or the platform `SQLException` ("connection is closed", SQLITE_MISUSE).
     * OwnTV now keeps the database and routes corruption to the recovery screen instead of closing
     * it, so these failures are no longer survived — letting one through must crash and report the
     * real stack rather than keep the app running with a dead database. Only the lock-file failure
     * and the busy-timeout BEGIN failure remain recoverable.
     */
    private const val MAX_ROOM_RECOVERIES = 3

    private val roomRecoveries = java.util.concurrent.atomic.AtomicInteger()

    /**
     * A dead or wedged system server is the one failure no code can prevent, guard or retry: the
     * binder came back carrying the server's own bug, or carrying its death. Bounded like the other
     * fuses, so a misjudged signature cannot loop.
     */
    private const val MAX_SYSTEM_RECOVERIES = 3

    private val systemRecoveries = java.util.concurrent.atomic.AtomicInteger()

    /**
     * The line [write] marks a survived platform crash with. [CrashUploader] keys off it to keep
     * these reports out of the mail entirely — a diagnosed platform bug is not actionable, the
     * record stays on disk for manual exports only.
     */
    const val SURVIVED_LINE =
        "survived: platform crash recognized — main loop re-entered, the app kept running"

    /**
     * Unlike [SURVIVED_LINE], this one is deliberately mailed: a Room connection failure is worth
     * counting, even though the process no longer dies from it. [CrashUploader] filters on the
     * exact platform line only.
     */
    const val ROOM_SURVIVED_LINE =
        "survived: Room connection failure — the query was dropped, the app kept running"

    /**
     * The line [write] marks a survived system-server crash with. [CrashUploader] keys off it like
     * [SURVIVED_LINE]: a device rebooting its runtime is not actionable, the record stays on disk
     * for manual exports only.
     */
    const val SYSTEM_SURVIVED_LINE =
        "survived: system server failure recognized — the app kept running"

    /**
     * The fuse under every bystander recovery is spent: this process already survived
     * [MAX_SYSTEM_RECOVERIES] system-server failures, and each recovery nests another main loop on
     * the stack, so this one is allowed to be fatal. Written into the report so it says why it died
     * instead of looking like the filter missed a crash it was built for.
     */
    private const val SYSTEM_FUSE_SPENT_LINE =
        "recovery fuse spent: $MAX_SYSTEM_RECOVERIES system server failures already survived this run; this one is fatal"

    /** Install from `Application.onCreate`, before anything else can throw. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // A dying or wedged system server is checked first: nothing of ours can prevent, guard
            // or retry it, and whatever thread surfaced the exception is only the messenger. On the
            // main thread the loop is re-entered like the platform recovery; on any other thread
            // returning here ends only that thread — during a runtime restart the framework kills
            // the whole process within seconds anyway.
            if (isRecoverableSystemServerCrash(error)) {
                if (systemRecoveries.get() < MAX_SYSTEM_RECOVERIES) {
                    systemRecoveries.incrementAndGet()
                    runCatching { write(app, thread, error, note = SYSTEM_SURVIVED_LINE) }
                    if (thread === Looper.getMainLooper().thread) {
                        Looper.loop()
                        exitProcess(2)
                    }
                    return@setDefaultUncaughtExceptionHandler
                }
                // Fuse spent: record the real reason this bystander crash is now fatal, then let
                // the process die the normal way.
                runCatching { write(app, thread, error, note = SYSTEM_FUSE_SPENT_LINE) }
                if (previous != null) previous.uncaughtException(thread, error) else exitProcess(2)
                return@setDefaultUncaughtExceptionHandler
            }
            // Room's invalidation flows can lose their connection to a cancellation race. Nothing
            // in the coroutine hierarchy can retry that query, but nothing needs the thread either:
            // returning here ends only this dispatcher thread; the app and its UI stay alive.
            if (isRecoverableRoomConnectionCrash(error) &&
                roomRecoveries.get() < MAX_ROOM_RECOVERIES
            ) {
                roomRecoveries.incrementAndGet()
                runCatching { write(app, thread, error, note = ROOM_SURVIVED_LINE) }
                if (thread === Looper.getMainLooper().thread) {
                    Looper.loop()
                    exitProcess(2)
                }
                return@setDefaultUncaughtExceptionHandler
            }
            // The one documented exception to "the original handler still gets the original
            // throwable": a recognized platform crash on the main thread is survived instead of
            // delegating, because delegating means dying to a framework cleanup race we cannot
            // prevent (see [isRecoverablePlatformCrash]).
            if (
                thread === Looper.getMainLooper().thread &&
                platformRecoveries.get() < MAX_PLATFORM_RECOVERIES &&
                isRecoverablePlatformCrash(error)
            ) {
                platformRecoveries.incrementAndGet()
                runCatching { write(app, thread, error, survived = true) }
                // The message that crashed is already dispatched and gone; everything queued after
                // it is healthy. The loop does not return — the exit below is a safety net.
                Looper.loop()
                exitProcess(2)
            }
            // Never let the recorder itself be the reason the process dies differently than it would
            // have: whatever happens here, the original handler still gets the original throwable.
            runCatching { write(app, thread, error) }
            if (previous != null) previous.uncaughtException(thread, error) else exitProcess(2)
        }
    }

    /**
     * Record a handled, non-fatal failure on disk so the next launch can mail it. The crash file
     * keeps the same format as an uncaught crash; unlike [SURVIVED_LINE]/[SYSTEM_SURVIVED_LINE] a
     * database corruption report is mailed because it is a real data-integrity event.
     */
    fun recordHandled(context: Context, error: Throwable, note: String?) {
        val app = context.applicationContext
        runCatching { write(app, Thread.currentThread(), error, note = note) }
    }

    /** The recorded crash, or null when the app has never gone down on this device. */
    fun read(context: Context): String? =
        runCatching { crashFile(context).takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() } }.getOrNull()

    /** The on-disk crash file — also the source [CrashUploader] sends and the export reads. */
    fun crashFile(context: Context): File =
        File(File(context.applicationContext.filesDir, "diagnostics"), FILE_NAME)

    /**
     * Device facts an anonymous report otherwise cannot supply: the crash mail has no reply channel,
     * so the ROM fingerprint, ABI/bitness, heap class and RAM are recorded at write time. They tell
     * "the same vendor firmware again" apart from a random sample, and show whether the universal
     * APK ran its 32-bit slice.
     */
    private fun environment(context: Context): String = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val processBits = if (Process.is64Bit()) "64-bit" else "32-bit"
        val heapMiB = Runtime.getRuntime().maxMemory() shr 20
        "ABIs ${Build.SUPPORTED_ABIS.joinToString()} · $processBits process · heap ${heapMiB} MiB" +
            " (class ${am.memoryClass}/${am.largeMemoryClass} MiB, lowRam=${am.isLowRamDevice})" +
            " · RAM ${mem.totalMem shr 20} MiB, free ${mem.availMem shr 20} MiB" +
            " · uptime ${SystemClock.elapsedRealtime() / 1000} s"
    }.getOrElse { "environment unavailable: ${it.javaClass.simpleName}" }

    /**
     * Short grouping key for the crash mail: the root exception class plus the first frames of its
     * stack. Following the cause chain avoids grouping unrelated framework-wrapper failures together.
     * Obfuscated names are stable within a release, and the version in the mail subject separates
     * releases, so identical reports thread together without exposing the whole trace in the subject.
     */
    private fun signature(error: Throwable): String = CrashSignature.of(error)

    @Synchronized
    private fun write(
        context: Context,
        thread: Thread,
        error: Throwable,
        survived: Boolean = false,
        note: String? = null,
    ) {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        val appName = runCatching {
            context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        }.getOrDefault("МОЁ ТВ")
        val text = buildString {
            appendLine("$appName ${CoreBuildInfo.versionName} (${CoreBuildInfo.versionCode})")
            appendLine("${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}, patch ${Build.VERSION.SECURITY_PATCH})")
            appendLine("build ${Build.FINGERPRINT}")
            appendLine(environment(context))
            appendLine("Crashed $stamp on thread \"${thread.name}\"")
            appendLine("signature ${signature(error)}")
            if (survived) {
                appendLine(SURVIVED_LINE)
            }
            if (note != null) {
                appendLine(note)
            }
            appendLine()
            appendLine(android.util.Log.getStackTraceString(error))
            val live = runCatching { diagnostics?.invoke() }.getOrNull().orEmpty()
            if (live.isNotBlank()) {
                appendLine("--- live diagnostics leading up to the crash ---")
                appendLine(live)
            }
        }
        val f = crashFile(context)
        f.parentFile?.mkdirs()
        f.writeText(text)
    }
}
