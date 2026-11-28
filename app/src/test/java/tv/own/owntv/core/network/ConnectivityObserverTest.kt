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

    private fun deadSystemException(): Throwable =
        Class.forName("android.os.DeadSystemException")
            .getDeclaredConstructor()
            .newInstance() as Throwable
}
