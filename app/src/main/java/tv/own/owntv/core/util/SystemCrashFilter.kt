package tv.own.owntv.core.util

import android.os.RemoteException

/**
 * The system-server family of crashes the recorder is allowed to survive instead of dying to: the
 * failure lived in `system_server`, and the app is only the bystander whose binder call came back
 * carrying the bad news. Two signatures, both seen in the wild on 2026-12-02:
 *
 * 1. `DeadSystemException` — crash signature 205a28f2, VS KIII PRO, Android 7.1.2 (userdebug).
 *    system_server died, and media3's `WakeLockManager`, releasing its wake lock on the playback
 *    thread during a live-TV reconnect, was the first code to touch the dead binder. From that
 *    moment every binder call in the process throws, and the framework's runtime restart kills
 *    every app within seconds — surviving buys nothing but a quiet death instead of a mail.
 *
 * 2. A server crash reconstructed client-side — crash signature 14aabde3, Transpeed H616, Android
 *    10 (spoofed sailfish userdebug). `ActivityStack.completePauseLocked` threw an NPE inside
 *    system_server; the pause acknowledgment transaction — pure bookkeeping of a pause that had
 *    already happened on the app side — crashed on the main thread decoding the reply. The server
 *    caught its own bug and returned it; the app has nothing to retry and nothing to guard.
 *
 * Recognition is deliberately strict:
 *
 * - `DeadSystemException` anywhere in the cause chain. A dead system server can never be an app
 *   bug, so frames of ours on the stack do not exclude it. It is matched by class name, not with
 *   `is`: the class is API 24, and referencing it would make this file unloadable on our API 23 floor.
 * - Otherwise, a `RemoteException` whose own stack carries `com.android.server.` frames — and only
 *   when no frame of ours is in the local stack: a remote failure surfacing at one of our call
 *   sites is a state the calling code may legitimately want to handle itself.
 *
 * The frame check is the real key: `Parcel.readException` carries the server's trace back with the
 * reply, either as frames of the reconstructed exception or verbatim inside its
 * `"Remote stack trace:"` message, and the `com.android.server` package does not exist on the app
 * side of the binder — a locally created exception can never hold those frames. Both shapes are
 * accepted (crash 03f96c45 arrived as message text); a remote exception whose message is present
 * but is not the marker is rejected even with server frames: that is an ordinary remote failure
 * wearing an unusual stack, not a server crash reply.
 *
 * A plain `RemoteException` (a service that answered with an error), a `DeadObjectException` (one
 * service died while the system lives on) and vendor traces outside `com.android.server.` all die
 * the normal way.
 */

private const val DEAD_SYSTEM_EXCEPTION = "android.os.DeadSystemException"

/** True when [error] is one of the system-server crashes described above. */
fun isRecoverableSystemServerCrash(error: Throwable): Boolean {
    // The local stack is the app's view of where the reply landed. A reconstructed server crash
    // that touches a frame of ours is a call we made and may want to guard; framework-owned
    // transactions have no frames of ours anywhere in the stack.
    val appFrames = error.stackTrace.any { it.className.startsWith("tv.own") }
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth <= 10) {
        if (current.javaClass.name == DEAD_SYSTEM_EXCEPTION) return true
        if (!appFrames && current is RemoteException && isServerCrashReply(current)) return true
        current = current.cause
        depth++
    }
    return false
}

/** The one remote reply that means the server failed on its own — see the class KDoc. */
private fun isServerCrashReply(remote: RemoteException): Boolean {
    val message = remote.message
    if (message != null && !message.startsWith("Remote stack trace")) {
        return false
    }
    // On a device the server's trace usually arrives as TEXT inside the message ("Remote stack
    // trace:" followed by the frames) while the exception's own stack is the client-side reply
    // path in `android.os.Parcel`. Checking only the stack missed exactly that shape: crash
    // 03f96c45 (1.22/195, Transpeed H616, Android 10) was the same completePauseLocked NPE as
    // 14aabde3 and was still mailed as fatal. A reconstructed trace in the stack is accepted too.
    if (message != null && message.contains("com.android.server.")) return true
    return remote.stackTrace.any { it.className.startsWith("com.android.server.") }
}
