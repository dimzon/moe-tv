package tv.own.owntv.core.database

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only the two database signatures seen in the field are recognized; anything else still crashes. */
class DatabaseFailuresTest {

    @Test
    fun `room closed connection crash is recognized verbatim`() {
        val error = IllegalStateException(
            "attempt to re-open an already-closed object: SQLiteDatabase: " +
                "/data/user/0/com.github.dimzon.owntv/databases/owntv.db",
        )
        assertTrue(error.isClosedDatabaseFailure())
        assertTrue(isRecoverableRoomClosedDatabaseCrash(error))
    }

    @Test
    fun `another illegal state is not survived`() {
        val error = IllegalStateException("check failed")
        assertFalse(error.isClosedDatabaseFailure())
        assertFalse(isRecoverableRoomClosedDatabaseCrash(error))
    }

    @Test
    fun `closed connection wording without sqlite database is not survived`() {
        val error = IllegalStateException("attempt to re-open an already-closed object")
        assertFalse(isRecoverableRoomClosedDatabaseCrash(error))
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
