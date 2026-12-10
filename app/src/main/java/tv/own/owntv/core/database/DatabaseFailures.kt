package tv.own.owntv.core.database

import android.database.SQLException
import android.database.sqlite.SQLiteDatabaseCorruptException
import java.io.FileNotFoundException

/**
 * Room 2.8 marks a suspending query or an invalidation-tracker operation that reaches an already
 * closed connection in one of two shapes:
 *
 * - `IllegalStateException` ("attempt to re-open an already-closed object: SQLiteDatabase: …") from
 *   the suspending-query path;
 * - the platform `SQLException` ("Error code: 21, message: connection is closed") from
 *   `useConnection` in the connection pool (crash ad222285, 1.20/183, TUVIO Android 11) — code 21
 *   is SQLITE_MISUSE, i.e. a statement run on a connection that was closed underneath it.
 *
 * The app never closes [OwnTVDatabase] itself, so both are library races around a connection torn
 * down under a still-running flow — not a programming error in a DAO call site. Deliberately
 * strict: a different `IllegalStateException`, and a `SQLException` with any other message or
 * error code, must still crash.
 */
fun Throwable.isClosedDatabaseFailure(): Boolean =
    isAlreadyClosedObjectFailure() || isClosedConnectionFailure()

private fun Throwable.isAlreadyClosedObjectFailure(): Boolean =
    this is IllegalStateException &&
        message?.contains("already-closed object") == true &&
        message?.contains("SQLiteDatabase") == true

private fun Throwable.isClosedConnectionFailure(): Boolean =
    this is SQLException &&
        message?.contains("Error code: 21") == true &&
        message?.contains("connection is closed") == true

/**
 * Room's connection manager could not even open its connection because the database's lock file is
 * not writable ("Unable to lock file: …/owntv.db.lck", EACCES). Seen on a rooted userdebug box
 * (crash 5ba37aa5, 1.20/183) whose app data had evidently been written under another owner: the
 * database had been open all session, and this was the invalidation tracker's lazily created
 * connection. The flow is dropped like the closed-connection race; the next launch's startup probe
 * routes a database that cannot be opened to the recovery screen, where the user may reset it.
 * Deliberately strict: the lock-file message AND a file-open failure in the cause chain, so an
 * unrelated `IllegalStateException` still crashes.
 */
fun Throwable.isDatabaseLockFailure(): Boolean {
    var lockMessage = false
    var fileFailure = false
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth <= MAX_CAUSE_DEPTH) {
        val message = current.message
        if (message?.contains("Unable to lock file") == true && message.contains(".lck")) lockMessage = true
        if (current is FileNotFoundException) fileFailure = true
        current = current.cause
        depth++
    }
    return lockMessage && fileFailure
}

/** SQLite reports a damaged database file (the 1.15 crash during an EPG title search). */
fun Throwable.isCorruptDatabaseFailure(): Boolean =
    this is SQLiteDatabaseCorruptException ||
        message?.contains("database disk image is malformed", ignoreCase = true) == true

/**
 * Room connection failures the recorder may survive instead of dying to: a connection closed under
 * a running flow, or a connection that could not be opened because its lock file is not writable.
 * Both leave the coroutine dead and the thread unnecessary, while the app stays alive and the next
 * launch's database probe can offer the recovery screen. Narrow enough to live next to the
 * platform-crash filter in [tv.own.owntv.core.util.CrashRecorder].
 */
fun isRecoverableRoomConnectionCrash(error: Throwable): Boolean =
    error.isClosedDatabaseFailure() || error.isDatabaseLockFailure()

private const val MAX_CAUSE_DEPTH = 10
