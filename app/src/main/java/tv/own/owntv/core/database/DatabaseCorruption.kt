package tv.own.owntv.core.database

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.annotation.VisibleForTesting
import tv.own.owntv.core.util.CrashRecorder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SQLite corruption keeps the database file on disk instead of letting Android's
 * `DefaultDatabaseErrorHandler` close and delete it.
 *
 * The framework handler is installed by default whenever `SQLiteDatabase.openOrCreateDatabase`
 * is called with a null error handler — which is exactly what `AndroidSQLiteDriver.open` does. On
 * any `SQLiteDatabaseCorruptException` (code 11 `SQLITE_CORRUPT` or code 26 `SQLITE_NOTADB`);
 * range/read cursors call `SQLiteDatabase.onCorruption()` from `SQLiteQuery.fillWindow` — the
 * default handler:
 *
 * 1. closes the platform `SQLiteDatabase`, and
 * 2. deletes `owntv.db` (and its `-wal`/`-shm`/`-journal` files).
 *
 * Room's `PassthroughConnectionPool` keeps its one `SupportSQLiteConnection` forever. After that
 * close every later query fails with `SQLITE_MISUSE "connection is closed"` or `attempt to re-open
 * an already-closed object: SQLiteDatabase`, and the real corruption is invisible. Worse, the user's
 * favourites, history, renames and reminders have already been deleted silently.
 *
 * [OwnTVDatabaseErrorHandler] never closes or deletes anything. It records a persistent marker so
 * the next launch routes to the recovery screen with the data still on the device, and writes a
 * crash report with the call stack that hit the corrupt page (so the real cause reaches the
 * maintainer even when a `runCatching`/`SyncManager` swallows the exception).
 */
internal class OwnTVDatabaseErrorHandler(
    context: Context,
) : DatabaseErrorHandler {
    private val appContext = context.applicationContext

    override fun onCorruption(dbObj: SQLiteDatabase) {
        val path = runCatching { dbObj.path }.getOrNull() ?: OwnTVDatabase.NAME
        Log.e(TAG, "SQLite reported database corruption in $path — keeping the file for recovery")
        if (!recorded.compareAndSet(false, true)) return
        val snapshot = IllegalStateException("SQLite reported database corruption in $path")
        DatabaseCorruption.record(appContext, path, snapshot)
    }

    private companion object {
        const val TAG = "OwnTVDatabase"
        val recorded = AtomicBoolean(false)
    }
}

/**
 * Persistent marker and diagnostic report for a database SQLITE_CORRUPT event.
 *
 * The marker lives outside the database directory, so it survives Room's file layout and a later
 * explicit reset can clear it separately. [record] writes both the marker and a crash report
 * through [CrashRecorder]; `CrashUploader` will mail the report on the next launch because the
 * database is kept instead of being dropped.
 */
object DatabaseCorruption {
    private const val MARKER_NAME = "database_corruption.txt"
    private const val DIAGNOSTICS_DIR = "diagnostics"
    private const val MAX_STACK_FRAMES = 10
    private const val SUMMARY_LINES = 8

    /** The marker file used by [hasMarker]/[read]/[record]/[clear]. */
    fun markerFile(context: Context): File =
        File(File(context.applicationContext.filesDir, DIAGNOSTICS_DIR), MARKER_NAME)

    fun hasMarker(context: Context): Boolean = markerFile(context).isFile

    /** First recorded corruption summary, or null when no corruption marker is present. */
    fun read(context: Context): String? = runCatching {
        val file = markerFile(context)
        if (!file.isFile) null else file.readText().takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Bounded summary for the recovery screen: event/time/database/thread and top call frames. */
    fun summary(context: Context): String? = summarize(read(context))

    @VisibleForTesting
    internal fun summarize(marker: String?): String? {
        if (marker.isNullOrBlank()) return null
        return buildString {
            marker.lines().take(SUMMARY_LINES).forEachIndexed { index, line ->
                if (index > 0) append('\n')
                append(line)
            }
        }
    }

    internal fun record(context: Context, dbPath: String, snapshot: Throwable) {
        val marker = markerFile(context)
        if (!marker.isFile) {
            runCatching {
                marker.parentFile?.mkdirs()
                marker.writeText(
                    formatMarker(
                        epochMs = System.currentTimeMillis(),
                        dbPath = dbPath,
                        threadName = Thread.currentThread().name,
                        frames = snapshot.stackTrace,
                    ),
                )
            }.onFailure { Log.w(TAG, "could not write database corruption marker: ${it.message}") }
        }
        CrashRecorder.recordHandled(
            context,
            snapshot,
            "SQLite database corruption — file kept for recovery",
        )
    }

    fun clear(context: Context) {
        runCatching { markerFile(context).delete() }
    }

    @VisibleForTesting
    internal fun formatMarker(
        epochMs: Long,
        dbPath: String,
        threadName: String,
        frames: Array<StackTraceElement>,
    ): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochMs))
        return buildString {
            appendLine("SQLite reported database corruption (file kept for recovery)")
            appendLine("time: $stamp")
            appendLine("database: $dbPath")
            appendLine("thread: $threadName")
            frames.take(MAX_STACK_FRAMES).forEach { frame ->
                appendLine("at $frame")
            }
        }.trimEnd()
    }

    private const val TAG = "OwnTVDatabase"
}
