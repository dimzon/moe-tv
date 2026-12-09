package tv.own.owntv.core.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The system-server crashes the recorder is allowed to survive are recognized, and nothing else is. */
class SystemCrashFilterTest {

    // The mockable android.jar empties constructor bodies, so a RemoteException's detail message is
    // null on the JVM. The filter treats a null message as "no marker": recognition then keys on
    // the com.android.server frames alone — exactly how the reconstructed reply reaches the filter
    // on a device, minus the message marker.

    /** Verbatim shape of the 2026-12-02 crash 205a28f2: KIII PRO, Android 7.1.2 userdebug —
     * system_server died and media3's WakeLockManager was the first to touch the dead binder. */
    private fun deadSystemCrash(): Throwable = RuntimeException(
        android.os.DeadSystemException(),
    ).apply {
        stackTrace = arrayOf(
            StackTraceElement("android.os.PowerManager\$WakeLock", "release", "PowerManager.java", 1294),
            StackTraceElement("android.os.PowerManager\$WakeLock", "release", "PowerManager.java", 1270),
            StackTraceElement(
                "androidx.media3.common.util.WakeLockManager\$WakeLockManagerInternal",
                "updateWakeLock", "WakeLockManager.java", 163,
            ),
            StackTraceElement(
                "androidx.media3.common.util.WakeLockManager\$WakeLockManagerInternal",
                "access\$100", "WakeLockManager.java", 125,
            ),
            StackTraceElement(
                "androidx.media3.common.util.WakeLockManager",
                "lambda\$postUpdateWakeLock\$2", "WakeLockManager.java", 115,
            ),
            StackTraceElement("android.os.Handler", "handleCallback", "Handler.java", 751),
            StackTraceElement("android.os.Handler", "dispatchMessage", "Handler.java", 95),
            StackTraceElement("android.os.Looper", "loop", "Looper.java", 154),
            StackTraceElement("android.os.HandlerThread", "run", "HandlerThread.java", 61),
        )
    }

    /** Verbatim shape of the 2026-12-02 crash 14aabde3: Transpeed H616 — the server's own
     * completePauseLocked NPE returned to the main thread as the pause acknowledgment. */
    private fun pauseAckCrash(): Throwable {
        val remote = android.os.RemoteException("Remote stack trace:").apply {
                stackTrace = arrayOf(
                    StackTraceElement(
                        "com.android.server.wm.ActivityStack", "completePauseLocked",
                        "ActivityStack.java", 1847,
                    ),
                    StackTraceElement(
                        "com.android.server.wm.ActivityStack", "activityPausedLocked",
                        "ActivityStack.java", 1773,
                    ),
                    StackTraceElement(
                        "com.android.server.wm.ActivityTaskManagerService", "activityPaused",
                        "ActivityTaskManagerService.java", 1699,
                    ),
                    StackTraceElement(
                        "android.app.IActivityTaskManager\$Stub", "onTransact",
                        "IActivityTaskManager.java", 1981,
                    ),
                    StackTraceElement("android.os.Binder", "execTransactInternal", "Binder.java", 1021),
                )
            }
        return NullPointerException(
            "Attempt to read from field 'com.android.server.wm.TaskRecord " +
                "com.android.server.wm.ActivityRecord.task' on a null object reference",
        ).apply {
            stackTrace = arrayOf(
                StackTraceElement("android.os.Parcel", "createException", "Parcel.java", 2077),
                StackTraceElement("android.os.Parcel", "readException", "Parcel.java", 2039),
                StackTraceElement("android.os.Parcel", "readException", "Parcel.java", 1987),
                StackTraceElement(
                    "android.app.IActivityTaskManager\$Stub\$Proxy", "activityPaused",
                    "IActivityTaskManager.java", 4489,
                ),
                StackTraceElement(
                    "android.app.servertransaction.PauseActivityItem", "postExecute",
                    "PauseActivityItem.java", 64,
                ),
                StackTraceElement(
                    "android.app.servertransaction.TransactionExecutor", "executeLifecycleState",
                    "TransactionExecutor.java", 177,
                ),
                StackTraceElement(
                    "android.app.servertransaction.TransactionExecutor", "execute",
                    "TransactionExecutor.java", 97,
                ),
                StackTraceElement("android.app.ActivityThread\$H", "handleMessage", "ActivityThread.java", 2016),
            )
            initCause(remote)
        }
    }

    @Test
    fun `the dead system release crash is recognized`() {
        assertTrue(isRecoverableSystemServerCrash(deadSystemCrash()))
    }

    @Test
    fun `a bare dead system exception is recognized`() {
        assertTrue(isRecoverableSystemServerCrash(android.os.DeadSystemException()))
    }

    @Test
    fun `the server crash reply during a pause is recognized`() {
        assertTrue(isRecoverableSystemServerCrash(pauseAckCrash()))
    }

    /** Verbatim shape of crash 03f96c45 (1.22/195, Transpeed H616, Android 10): the server's trace
     *  arrives as TEXT inside the RemoteException's message, while the exception's own stack is the
     *  client-side binder reply path in android.os.Parcel. */
    @Test
    fun `the pause ack reply is recognized when the server trace arrives as message text`() {
        val remote = object : android.os.RemoteException() {
            override val message: String?
                get() = "Remote stack trace:\n" +
                    "\tat com.android.server.wm.ActivityStack.completePauseLocked(ActivityStack.java:1847)\n" +
                    "\tat com.android.server.wm.ActivityStack.activityPausedLocked(ActivityStack.java:1773)"
        }.apply {
            stackTrace = arrayOf(
                StackTraceElement("android.os.Parcel", "createException", "Parcel.java", 2077),
                StackTraceElement("android.os.Parcel", "readException", "Parcel.java", 2039),
            )
        }
        val error = NullPointerException(
            "Attempt to read from field 'com.android.server.wm.TaskRecord " +
                "com.android.server.wm.ActivityRecord.task' on a null object reference",
        ).apply {
            stackTrace = arrayOf(
                StackTraceElement("android.os.Parcel", "createException", "Parcel.java", 2077),
                StackTraceElement("android.os.Parcel", "readException", "Parcel.java", 2039),
                StackTraceElement(
                    "android.app.IActivityTaskManager\$Stub\$Proxy", "activityPaused",
                    "IActivityTaskManager.java", 4489,
                ),
                StackTraceElement(
                    "android.app.servertransaction.PauseActivityItem", "postExecute",
                    "PauseActivityItem.java", 64,
                ),
            )
            initCause(remote)
        }
        assertTrue(isRecoverableSystemServerCrash(error))
    }

    @Test
    fun `dead system exception at one of our call sites is still recognized`() {
        val error = RuntimeException(android.os.DeadSystemException()).apply {
            stackTrace = arrayOf(
                StackTraceElement("android.os.PowerManager\$WakeLock", "release", "PowerManager.java", 1294),
                StackTraceElement("tv.own.owntv.player.PlaybackEngine", "stop", "PlaybackEngine.kt", 88),
            )
        }
        assertTrue(isRecoverableSystemServerCrash(error))
    }

    @Test
    fun `the server crash reply at one of our call sites is not survived`() {
        val error = pauseAckCrash().apply {
            stackTrace = stackTrace.copyOf(stackTrace.size + 1).also { copy ->
                copy[copy.size - 1] =
                    StackTraceElement("tv.own.owntv.player.PlaybackEngine", "stop", "PlaybackEngine.kt", 88)
            }
        }
        assertFalse(isRecoverableSystemServerCrash(error))
    }

    @Test
    fun `a plain remote exception is not survived`() {
        val error = IllegalStateException("player restart failed").apply {
            initCause(android.os.RemoteException("operation not supported"))
        }
        assertFalse(isRecoverableSystemServerCrash(error))
    }

    @Test
    fun `a dead object exception is not survived`() {
        // One service died while the system lives on: the app may need to re-establish, not survive.
        assertFalse(isRecoverableSystemServerCrash(android.os.DeadObjectException()))
    }

    @Test
    fun `a vendor remote trace is not survived`() {
        val remote = android.os.RemoteException("Remote stack trace:").apply {
                stackTrace = arrayOf(
                    StackTraceElement("vendor.mediatek.hardware.powerservice", "notify", "PowerService.cpp", 412),
                )
            }
        val error = NullPointerException("something on the main thread").apply {
            stackTrace = arrayOf(
                StackTraceElement("android.os.Parcel", "createException", "Parcel.java", 2077),
            )
            initCause(remote)
        }
        assertFalse(isRecoverableSystemServerCrash(error))
    }

    @Test
    fun `an unrelated npe is not survived`() {
        val error = NullPointerException("view.mContext must not be null").apply {
            stackTrace = arrayOf(
                StackTraceElement("tv.own.owntv.player.PlaybackEngine", "attach", "PlaybackEngine.kt", 42),
            )
        }
        assertFalse(isRecoverableSystemServerCrash(error))
    }
}
