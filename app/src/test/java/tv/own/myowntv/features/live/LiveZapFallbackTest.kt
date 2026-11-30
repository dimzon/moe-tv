package tv.own.myowntv.features.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

/** When the active zap context has no neighbour, CH+/- must still leave the channel on screen. */
class LiveZapFallbackTest {

    private fun channel(id: Long) = ChannelEntity(name = "Ch $id", remoteId = "ch$id")
    private val channels = listOf(channel(1), channel(2), channel(3))

    @Test
    fun `a neighbouring channel is used when there is one`() {
        assertEquals("ch3", fallbackZapTarget(channels, "ch2", +1)?.remoteId)
        assertEquals("ch1", fallbackZapTarget(channels, "ch2", -1)?.remoteId)
    }

    @Test
    fun `the ends wrap so the key never dead-ends`() {
        assertEquals("ch1", fallbackZapTarget(channels, "ch3", +1)?.remoteId)
        assertEquals("ch3", fallbackZapTarget(channels, "ch1", -1)?.remoteId)
    }

    @Test
    fun `a broken channel id outside the list still has a destination`() {
        assertEquals("ch1", fallbackZapTarget(channels, "gone", -1)?.remoteId)
        assertEquals("ch3", fallbackZapTarget(channels, null, +1)?.remoteId)
        assertEquals("ch1", fallbackZapTarget(channels, null, -1)?.remoteId)
    }

    @Test
    fun `a list with no other channel is the only case with no target`() {
        assertNull(fallbackZapTarget(listOf(channel(1)), "ch1", +1))
        assertNull(fallbackZapTarget(emptyList(), null, -1))
    }
}
