package tv.own.owntv.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class HandoverGateTest {

    @Test
    fun `only the first opening handover reaches the controller`() = runBlocking {
        val gate = HandoverGate()
        val decisions = mutableListOf<String>()
        gate.once { decisions += "provider refuses ExoPlayer's signed segment URLs" }
        gate.once { decisions += "ExoPlayer error before first frame: provider refuses ExoPlayer's signed segment URLs" }
        assertEquals(listOf("provider refuses ExoPlayer's signed segment URLs"), decisions)
    }

    @Test
    fun `a fresh attempt gets its own gate`() = runBlocking {
        val first = HandoverGate()
        val second = HandoverGate()
        val decisions = mutableListOf<String>()
        first.once { decisions += "first" }
        second.once { decisions += "second" }
        assertEquals(listOf("first", "second"), decisions)
    }
}
