package tv.own.myowntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.settings.PlayerRemoteOptions

class PlayerChannelKeysTest {
    @Test
    fun `d-pad up is the previous channel like the list`() {
        assertEquals(-1, dpadZapDirection(up = true, PlayerRemoteOptions()))
        assertEquals(1, dpadZapDirection(up = false, PlayerRemoteOptions()))
    }

    @Test
    fun `swapping flips the d-pad only`() {
        val swapped = PlayerRemoteOptions(swapChannelKeys = true)
        assertEquals(1, dpadZapDirection(up = true, swapped))
        assertEquals(-1, dpadZapDirection(up = false, swapped))
        // CH+ names the channel number, not the list row: it is always next, swapped or not.
        assertEquals(1, channelKeyDirection(up = true))
        assertEquals(-1, channelKeyDirection(up = false))
    }

    @Test
    fun numberKeysTuneOnlyWhenBothSettingsAreOn() {
        assertTrue(numberKeysTune(channelNumbersOn = true, PlayerRemoteOptions()))
        assertFalse(numberKeysTune(channelNumbersOn = true, PlayerRemoteOptions(numberKeysTune = false)))
        assertFalse(numberKeysTune(channelNumbersOn = false, PlayerRemoteOptions()))
        assertFalse(numberKeysTune(channelNumbersOn = false, PlayerRemoteOptions(numberKeysTune = false)))
    }
}
