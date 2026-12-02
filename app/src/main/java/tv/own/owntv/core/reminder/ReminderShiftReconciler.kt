package tv.own.owntv.core.reminder

import tv.own.owntv.core.database.dao.ReminderDao

/**
 * Re-anchors a channel's reminders after its guide offset changes.
 *
 * A reminder stores the wall-clock time the viewer saw when they set it. If the guide is later
 * shifted, that instant no longer matches the broadcast — and the alarm would still fire at the old
 * time. Reminders created since database v11 also carry the programme's unshifted source window, so
 * here the alarm is moved by the *difference* in offsets; legacy rows (source times 0) are left
 * alone rather than guessed at.
 */
class ReminderShiftReconciler(
    private val reminderDao: ReminderDao,
    private val scheduler: ReminderAlarmScheduler,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun reconcile(channelId: String, minutes: Int) {
        val delta = minutes * 60_000L
        val now = clock()
        for (reminder in reminderDao.forChannel(channelId)) {
            if (reminder.sourceStartMs == 0L || reminder.sourceStopMs == 0L) continue
            val start = reminder.sourceStartMs + delta
            val stop = reminder.sourceStopMs + delta
            if (start == reminder.startMs && stop == reminder.stopMs) continue

            // The row's identity is (channelId, startMs), so REPLACE gives it a new id — cancel the
            // old PendingIntent first; observeAll() then re-arms the whole set idempotently.
            scheduler.cancel(reminder.id)
            val moved = reminder.copy(startMs = start, stopMs = stop, updatedAt = now)
            val newId = reminderDao.upsert(moved)
            ReminderSchedule.wakeAtFor(moved, now)?.let { scheduler.arm(newId, it) }
        }
    }
}
