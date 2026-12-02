package tv.own.owntv.core.reminder

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.ReminderDao
import tv.own.owntv.core.database.entity.ReminderEntity

class ReminderShiftReconcilerTest {

    private val dao = FakeReminderDao()
    private val scheduler = FakeScheduler()
    private val reconciler = ReminderShiftReconciler(dao, scheduler, clock = { 1_000L })

    @Test
    fun `offset change moves the alarm to the new guide time`() = runTest {
        dao.emit(listOf(reminder(sourceStartMs = 7_000L, sourceStopMs = 17_000L)))

        reconciler.reconcile("channel", minutes = 10)

        val moved = dao.all().single()
        assertEquals(607_000L, moved.startMs)
        assertEquals(617_000L, moved.stopMs)
        assertEquals(listOf(1L), scheduler.cancelled)
        assertEquals(listOf(307_000L), scheduler.armed) // start - 5 min
    }

    @Test
    fun `legacy reminders without source times are left alone`() = runTest {
        dao.emit(listOf(reminder(sourceStartMs = 0L, sourceStopMs = 0L)))

        reconciler.reconcile("channel", minutes = 10)

        assertEquals(10_000L, dao.all().single().startMs)
        assertTrue(scheduler.cancelled.isEmpty())
        assertTrue(scheduler.armed.isEmpty())
    }

    @Test
    fun `an unchanged offset does not touch the alarm`() = runTest {
        dao.emit(listOf(reminder(sourceStartMs = 10_000L, sourceStopMs = 20_000L)))

        reconciler.reconcile("channel", minutes = 0)

        assertEquals(10_000L, dao.all().single().startMs)
        assertTrue(scheduler.cancelled.isEmpty())
    }

    private fun reminder(sourceStartMs: Long, sourceStopMs: Long) = ReminderEntity(
        id = 1,
        channelId = "channel",
        title = "Programme",
        startMs = 10_000L,
        stopMs = 20_000L,
        leadMinutes = 5,
        createdAt = 0L,
        updatedAt = 100L,
        sourceStartMs = sourceStartMs,
        sourceStopMs = sourceStopMs,
    )

    private class FakeScheduler : ReminderAlarmScheduler {
        val cancelled = ArrayList<Long>()
        val armed = ArrayList<Long>()
        override suspend fun rearmAll() = Unit
        override fun arm(id: Long, atMs: Long) { armed += atMs }
        override fun cancel(id: Long) { cancelled += id }
    }

    private class FakeReminderDao : ReminderDao {
        private val rows = MutableStateFlow<List<ReminderEntity>>(emptyList())
        fun emit(value: List<ReminderEntity>) { rows.value = value }
        override fun observeAll(): Flow<List<ReminderEntity>> = rows
        override suspend fun all(): List<ReminderEntity> = rows.value
        override suspend fun forChannel(channelId: String): List<ReminderEntity> =
            rows.value.filter { it.channelId == channelId }
        override suspend fun upsert(reminder: ReminderEntity): Long {
            rows.value = rows.value.filterNot { it.id == reminder.id } + reminder
            return reminder.id
        }
        override suspend fun delete(id: Long) { rows.value = rows.value.filterNot { it.id == id } }
        override suspend fun getById(id: Long): ReminderEntity? = rows.value.firstOrNull { it.id == id }
        override suspend fun getByChannelAndStart(channelId: String, startMs: Long): ReminderEntity? =
            rows.value.firstOrNull { it.channelId == channelId && it.startMs == startMs }
        override suspend fun removeIfOlderThan(channelId: String, startMs: Long, at: Long): Int = 0
        override suspend fun deleteEnded(now: Long): Int = 0
    }
}
