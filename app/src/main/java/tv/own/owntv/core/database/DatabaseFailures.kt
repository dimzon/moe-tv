package tv.own.owntv.core.database

import android.database.SQLException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDatabaseLockedException
import java.io.FileNotFoundException

/**
 * Room 2.8.5's two closed-connection shapes. They are NOT a normal Room race: the only way the
 * shared connection is closed is Android's `DefaultDatabaseErrorHandler` reacting to SQLITE_CORRUPT
 * (it calls `db.close()` and deletes the file). OwnTV now installs `OwnTVDatabaseErrorHandler` via
 * `OwnTVSQLiteDriver`, which keeps the database and marks it for recovery, so these strings should
 * not occur anymore. If they ever do, they are recorded as a fatal crash instead of being survived
 * with a dead database.
 *
 * `IllegalStateException` means `SQLiteDatabase`'s reference count reached zero; the platform
 * `SQLException` is `SQLITE_MISUSE` (21) from `SupportSQLiteConnection.prepare` seeing
 * `db.isOpen == false`. Kept for search's read-only convenience guard and diagnostics.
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

/**
 * `BEGIN` met a database another connection was writing to and the busy timeout ran out:
 * `SQLiteDatabaseLockedException` ("database is locked (code 5 SQLITE_BUSY)"). Measured in the
 * invalidation tracker's `syncTriggers` on a Hisilicon box (crash fb43541b, 1.23/201) while a
 * channel played: a writer transaction (bulk sync / a cancelled import rolling back on slow
 * storage) held the lock past the connection's busy timeout, and the tracker's trigger sync —
 * which no app code can retry — died with it. The flow is dropped like the closed-connection
 * race and the next collection re-syncs the triggers; `PRAGMA busy_timeout` in `onOpen` (see
 * DatabaseModule) makes the wait itself far less likely in the first place. Deliberately
 * strict: the locked-exception class itself, or code 5 with the locked wording — a `SQLITE_BUSY`
 * from genuinely stuck storage still crashes the same way it does today.
 */
fun Throwable.isDatabaseLockedBusyFailure(): Boolean =
    this is SQLiteDatabaseLockedException ||
        (this is SQLException &&
            message?.contains("code 5") == true &&
            message?.contains("database is locked") == true)

/** SQLite reports a damaged database file (the 1.15 crash during an EPG title search). */
fun Throwable.isCorruptDatabaseFailure(): Boolean =
    this is SQLiteDatabaseCorruptException ||
        message?.contains("database disk image is malformed", ignoreCase = true) == true

/**
 * Room connection failures the recorder may still survive: a connection that could not be opened
 * because its lock file is not writable, or a `BEGIN` that outwaited the busy timeout against
 * another writer. Both leave the coroutine dead and the thread unnecessary, while the database
 * itself remains usable for the next connection. Closed-connection errors are deliberately not
 * here: they mean the database was closed underneath Room (the old corruption aftermath) and the
 * app must not keep running on a dead connection.
 */
fun isRecoverableRoomConnectionCrash(error: Throwable): Boolean =
    error.isDatabaseLockFailure() || error.isDatabaseLockedBusyFailure()

private const val MAX_CAUSE_DEPTH = 10
