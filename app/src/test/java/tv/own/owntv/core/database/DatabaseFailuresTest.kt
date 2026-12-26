package tv.own.owntv.core.database

import android.database.SQLException
import android.database.sqlite.SQLiteDatabaseLockedException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

/** Only the database signatures seen in the field are recognized; anything else still crashes. */
class DatabaseFailuresTest {

    // The mockable android.jar empties constructor bodies, so a SQLException built here would have
    // a null message; the anonymous subclasses below supply the verbatim message instead.

    private fun sqlError(text: String): SQLException = object : SQLException() {
        override val message: String get() = text
    }

    @Test
    fun `room closed connection crash is recognized as the old corruption aftermath`() {
        val error = IllegalStateException(
            "attempt to re-open an already-closed object: SQLiteDatabase: " +
                "/data/user/0/com.github.dimzon.owntv/databases/owntv.db",
        )
        assertTrue(error.isClosedDatabaseFailure())
        // Closed connection is no longer survived: it means DefaultDatabaseErrorHandler closed the
        // database after SQLITE_CORRUPT. The custom error handler keeps the file and routes to
        // recovery; letting this through must report rather than keep a dead database running.
        assertFalse(isRecoverableRoomConnectionCrash(error))
    }

    @Test
    fun `another illegal state is not survived`() {
        val error = IllegalStateException("check failed")
        assertFalse(error.isClosedDatabaseFailure())
        assertFalse(isRecoverableRoomConnectionCrash(error))
    }

    @Test
    fun `closed connection wording without sqlite database is not survived`() {
        val error = IllegalStateException("attempt to re-open an already-closed object")
        assertFalse(isRecoverableRoomConnectionCrash(error))
    }

    @Test
    fun `room closed connection sql exception is recognized but no longer survived`() {
        // Crash ad222285 (1.20/183, TUVIO, Android 11): a statement ran on a connection the default
        // corruption handler had closed; SQLite reports SQLITE_MISUSE (21).
        val error = sqlError("Error code: 21, message: connection is closed")
        assertTrue(error.isClosedDatabaseFailure())
        assertFalse(isRecoverableRoomConnectionCrash(error))
    }

    @Test
    fun `a closed connection message without the misuse code is not survived`() {
        assertFalse(isRecoverableRoomConnectionCrash(sqlError("connection is closed")))
    }

    @Test
    fun `a misuse code with another message is not survived`() {
        assertFalse(
            isRecoverableRoomConnectionCrash(sqlError("Error code: 21, message: no such table: channels")),
        )
    }

    @Test
    fun `database locked busy failure is recognized verbatim`() {
        // Crash fb43541b (1.23/201, Hisilicon Hi3751V560): the invalidation tracker's syncTriggers
        // began a transaction against a database a writer still held and SQLite answered BUSY.
        val error = object : SQLiteDatabaseLockedException() {
            override val message: String get() = "database is locked (code 5 SQLITE_BUSY)"
        }
        assertTrue(error.isDatabaseLockedBusyFailure())
        assertTrue(isRecoverableRoomConnectionCrash(error))
        // The platform SQLException shape of the same code 5.
        assertTrue(sqlError("database is locked (code 5 SQLITE_BUSY)").isDatabaseLockedBusyFailure())
    }

    @Test
    fun `a locked wording without code 5 is not survived`() {
        assertFalse(isRecoverableRoomConnectionCrash(sqlError("database is locked")))
        assertFalse(isRecoverableRoomConnectionCrash(sqlError("Error code: 5, message: database disk image is malformed")))
    }

    @Test
    fun `room lock file failure is recognized from the retraced stack`() {
        // Crash 5ba37aa5 (1.20/183): the invalidation tracker lazily opened a connection and
        // Room's FileLock could not write the database's .lck file.
        val error = IllegalStateException(
            "Unable to open database '/data/user/0/com.github.dimzon.owntv/databases/owntv.db'. " +
                "Was a proper path / name used in Room's database builder?",
            IllegalStateException(
                "Unable to lock file: '/data/user/0/com.github.dimzon.owntv/databases/owntv.db.lck'.",
                FileNotFoundException(
                    "/data/user/0/com.github.dimzon.owntv/databases/owntv.db.lck: " +
                        "open failed: EACCES (Permission denied)",
                ),
            ),
        )
        assertTrue(error.isDatabaseLockFailure())
        assertTrue(isRecoverableRoomConnectionCrash(error))
    }

    @Test
    fun `a lock message without a file failure is not survived`() {
        val error = IllegalStateException("Unable to lock file: '/data/x/owntv.db.lck'.")
        assertFalse(error.isDatabaseLockFailure())
        assertFalse(isRecoverableRoomConnectionCrash(error))
    }

    @Test
    fun `a missing file without the lock message is not survived`() {
        val error = IllegalStateException("something failed", FileNotFoundException("owntv.db-journal"))
        assertFalse(error.isDatabaseLockFailure())
        assertFalse(isRecoverableRoomConnectionCrash(error))
    }

    @Test
    fun `a malformed database report is a corruption failure`() {
        assertTrue(
            IllegalStateException("database disk image is malformed (code 11)").isCorruptDatabaseFailure(),
        )
    }

    @Test
    fun `an unrelated sqlite error is not corruption`() {
        assertFalse(IllegalStateException("no such table: epg_programmes").isCorruptDatabaseFailure())
    }
}
