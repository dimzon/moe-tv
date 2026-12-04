package tv.own.owntv.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashSignatureTest {

    @Test
    fun `wrapper uses the root cause signature`() {
        val root = errorWithFrames(IllegalStateException("root"), frame("Root", "fail"))
        val wrapper = RuntimeException("Unable to start activity", root)

        assertEquals(CrashSignature.of(root), CrashSignature.of(wrapper))
    }

    @Test
    fun `real SmartRuTube report vectors stay stable`() {
        assertEquals(
            "cbc6205d",
            CrashSignature.of(
                "java.lang.NullPointerException",
                arrayOf(
                    frame("android.view.ViewConfiguration", "get"),
                    frame("android.view.View", "<init>"),
                    frame("android.view.View", "<init>"),
                    frame("android.view.ViewGroup", "<init>"),
                    frame("android.view.ViewGroup", "<init>"),
                    frame("androidx.recyclerview.widget.RecyclerView", "<init>"),
                    frame("androidx.leanback.widget.BaseGridView", "<init>"),
                    frame("androidx.leanback.widget.VerticalGridView", "<init>"),
                ),
            ),
        )
        assertEquals(
            "9a0bbbae",
            CrashSignature.of(
                "java.lang.NullPointerException",
                arrayOf(
                    frame("com.jakewharton.processphoenix.PhoenixActivity", "onCreate"),
                    frame("android.app.Activity", "performCreate"),
                    frame("android.app.Activity", "performCreate"),
                    frame("android.app.Instrumentation", "callActivityOnCreate"),
                    frame("android.app.ActivityThread", "performLaunchActivity"),
                ),
            ),
        )
        assertEquals(
            "0aa360c3",
            CrashSignature.of(
                "java.io.FileNotFoundException",
                arrayOf(
                    frame("android.content.res.AssetManager", "nativeOpenXmlAsset"),
                    frame("android.content.res.AssetManager", "openXmlBlockAsset"),
                    frame("android.content.res.ResourcesImpl", "loadXmlResourceParser"),
                ),
            ),
        )
    }

    @Test
    fun `message file and line changes do not affect the signature`() {
        val first = frame("Example", "crash", "First.kt", 10)
        val second = frame("Example", "crash", "Second.kt", 999)

        assertEquals(
            CrashSignature.of("java.lang.IllegalStateException", arrayOf(first)),
            CrashSignature.of("java.lang.IllegalStateException", arrayOf(second)),
        )
    }

    @Test
    fun `frames after the first eight do not affect the signature`() {
        val frames = (0..8).map { frame("Example", "method$it") }.toTypedArray()
        val changed = frames.copyOf().also { it[8] = frame("Other", "method") }

        assertEquals(
            CrashSignature.of("java.lang.IllegalStateException", frames),
            CrashSignature.of("java.lang.IllegalStateException", changed),
        )
    }

    @Test
    fun `cause traversal stops after ten links`() {
        val chain = mutableListOf(errorWithFrames(IllegalStateException("depth0"), frame("Root", "fail")))
        repeat(12) { chain += RuntimeException("wrapper", chain.last()) }

        val expectedRoot = chain[10]
        assertEquals(
            CrashSignature.of(expectedRoot.javaClass.name, expectedRoot.stackTrace),
            CrashSignature.of(chain.last()),
        )
    }

    @Test
    fun `cyclic causes terminate and still produce a signature`() {
        val first = IllegalStateException("first")
        val second = RuntimeException("second", first)
        first.initCause(second)

        assertTrue(CrashSignature.of(first).matches(Regex("[0-9a-f]{8}")))
    }

    @Test
    fun `the UGOOS connectivity crash keeps its own signature`() {
        assertEquals(
            "01fe1ee9",
            CrashSignature.of(
                remoteBinderCrash(
                    "android.app.AppOpsManager.checkPackage(AppOpsManager.java:7739)",
                    "com.android.server.ConnectivityService.getNetworkCapabilities(ConnectivityService.java:1669)",
                    "android.net.IConnectivityManager\$Stub.onTransact(IConnectivityManager.java:978)",
                    "android.os.Binder.execTransactInternal(Binder.java:1154)",
                    "android.os.Binder.execTransact(Binder.java:1123)",
                ),
            ),
        )
    }

    @Test
    fun `remote stack in the message separates binder failures`() {
        val connectivity = remoteBinderCrash(
            "com.android.server.ConnectivityService.getNetworkCapabilities(ConnectivityService.java:1669)",
        )
        val pause = remoteBinderCrash(
            "com.android.server.wm.ActivityStack.completePauseLocked(ActivityStack.java:1847)",
        )
        val bare = CrashSignature.of("android.os.RemoteException", emptyArray())

        assertNotEquals(bare, CrashSignature.of(connectivity))
        assertNotEquals(bare, CrashSignature.of(pause))
        assertNotEquals(CrashSignature.of(connectivity), CrashSignature.of(pause))
    }

    @Test
    fun `remote frames in the message survive framework wrappers`() {
        val root = remoteBinderCrash(
            "com.android.server.ConnectivityService.getNetworkCapabilities(ConnectivityService.java:1669)",
        )

        assertEquals(CrashSignature.of(root), CrashSignature.of(RuntimeException("query failed", root)))
    }

    @Test
    fun `source lines in a remote stack do not split reports`() {
        val first = remoteBinderCrash(
            "com.android.server.ConnectivityService.getNetworkCapabilities(ConnectivityService.java:1669)",
        )
        val second = remoteBinderCrash(
            "com.android.server.ConnectivityService.getNetworkCapabilities(ConnectivityService.java:9999)",
        )

        assertEquals(CrashSignature.of(first), CrashSignature.of(second))
    }

    /** Parcel.readException shape: the server's trace is in the message, the local stack is empty. */
    private fun remoteBinderCrash(vararg frames: String): Throwable =
        android.os.RemoteException(
            buildString {
                appendLine("Remote stack trace:")
                frames.forEach { appendLine("\tat $it") }
            },
        ).apply { stackTrace = emptyArray() }

    private fun errorWithFrames(error: Throwable, vararg frames: StackTraceElement): Throwable =
        error.apply { stackTrace = frames.toList().toTypedArray() }

    private fun frame(className: String, methodName: String, fileName: String = "Source.kt", line: Int = 1) =
        StackTraceElement(className, methodName, fileName, line)
}
