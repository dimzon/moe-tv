package tv.own.owntv.core.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The corruption marker must stay readable and bounded for the recovery screen. */
class DatabaseCorruptionTest {

    @Test
    fun `marker names the event, database, thread and a bounded stack`() {
        val frames = Array(20) { StackTraceElement("demo.Clazz$it", "method$it", "File.kt", it + 1) }
        val text = DatabaseCorruption.formatMarker(
            epochMs = 0L,
            dbPath = "/data/user/0/com.github.dimzon.owntv/databases/owntv.db",
            threadName = "DefaultDispatcher-worker-3",
            frames = frames,
        )
        assertTrue(text.contains("SQLite reported database corruption"))
        assertTrue(text.contains("database: /data/user/0/com.github.dimzon.owntv/databases/owntv.db"))
        assertTrue(text.contains("thread: DefaultDispatcher-worker-3"))
        assertTrue(text.contains("at demo.Clazz0.method0(File.kt:1)"))
        assertTrue(text.contains("at demo.Clazz9.method9(File.kt:10)"))
        assertFalse(text.contains("demo.Clazz10"))
        assertEquals(14, text.lines().size)
    }

    @Test
    fun `recovery summary keeps the header and first call frames only`() {
        val marker = DatabaseCorruption.formatMarker(
            epochMs = 0L,
            dbPath = "/data/user/0/com.github.dimzon.owntv/databases/owntv.db",
            threadName = "DefaultDispatcher-worker-3",
            frames = Array(20) { StackTraceElement("demo.Clazz$it", "method$it", "File.kt", it + 1) },
        )
        val summary = DatabaseCorruption.summarize(marker)!!
        assertEquals(8, summary.lines().size)
        assertTrue(summary.startsWith("SQLite reported database corruption"))
        assertTrue(summary.contains("at demo.Clazz3.method3(File.kt:4)"))
        assertFalse(summary.contains("demo.Clazz4"))
    }
}
