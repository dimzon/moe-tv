package tv.own.owntv.core.database

import android.database.sqlite.SQLiteDatabaseCorruptException

/**
 * Room 2.8 marks a suspending query or an invalidation-tracker operation that reaches an already
 * closed connection with this exact `IllegalStateException` ("attempt to re-open an already-closed
 * object: SQLiteDatabase: …"). The app never closes [OwnTVDatabase] itself, so this is a library
 * race around a connection that was torn down under a still-running flow — not a programming error
 * in a DAO call site. Deliberately strict: a different `IllegalStateException` must still crash.
 */
fun Throwable.isClosedDatabaseFailure(): Boolean =
    this is IllegalStateException &&
        message?.contains("already-closed object") == true &&
        message?.contains("SQLiteDatabase") == true

/** SQLite reports a damaged database file (the 1.15 crash during an EPG title search). */
fun Throwable.isCorruptDatabaseFailure(): Boolean =
    this is SQLiteDatabaseCorruptException ||
        message?.contains("database disk image is malformed", ignoreCase = true) == true

/** Narrow enough to live next to the platform-crash filter in [tv.own.owntv.core.util.CrashRecorder]. */
fun isRecoverableRoomClosedDatabaseCrash(error: Throwable): Boolean =
    error.isClosedDatabaseFailure()
