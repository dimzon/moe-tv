package tv.own.owntv.core.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectivityObserverTest {

    @Test
    fun `framework wrapper around DeadSystemException is recognized`() {
        val error = RuntimeException(deadSystemException())

        assertTrue(error.hasDeadSystemException())
    }

    @Test
    fun `direct DeadSystemException is recognized`() {
        assertTrue(deadSystemException().hasDeadSystemException())
    }

    @Test
    fun `DeadSystemException is found through nested wrappers`() {
        val error = RuntimeException("outer", RuntimeException("inner", deadSystemException()))

        assertTrue(error.hasDeadSystemException())
    }

    @Test
    fun `unrelated runtime failures are not swallowed`() {
        val error = RuntimeException("network failure", IllegalStateException("root"))

        assertFalse(error.hasDeadSystemException())
    }

    @Test
    fun `cyclic causes terminate without matching`() {
        val first = IllegalStateException("first")
        val second = RuntimeException("second", first)
        first.initCause(second)

        assertFalse(first.hasDeadSystemException())
    }

    @Test
    fun `SecurityException from a TV firmware is a transient connectivity failure`() {
        val error = SecurityException("Package android does not belong to 10148")

        assertTrue(error.isTransientConnectivityFailure())
    }

    @Test
    fun `SecurityException wrapped by the framework is still recognized`() {
        val error = RuntimeException("query failed", SecurityException("Package android does not belong to 10148"))

        assertTrue(error.isTransientConnectivityFailure())
    }

    @Test
    fun `DeadSystemException stays a transient connectivity failure`() {
        assertTrue(RuntimeException(deadSystemException()).isTransientConnectivityFailure())
    }

    @Test
    fun `ordinary runtime failures are not transient connectivity failures`() {
        val error = RuntimeException("network failure", IllegalStateException("root"))

        assertFalse(error.isTransientConnectivityFailure())
    }

    private fun deadSystemException(): Throwable =
        Class.forName("android.os.DeadSystemException")
            .getDeclaredConstructor()
            .newInstance() as Throwable
}
