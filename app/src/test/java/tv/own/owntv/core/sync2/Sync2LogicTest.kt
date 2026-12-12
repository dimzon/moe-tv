package tv.own.owntv.core.sync2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.backup.BackupManager

class Sync2LogicTest {

    @Test
    fun `derived subkeys are deterministic and distinct`() {
        val secret = Sync2Keys.newSecret()
        val (auth1, enc1) = Sync2Keys.derive(secret)
        val (auth2, enc2) = Sync2Keys.derive(secret)
        assertEquals(auth1, auth2)
        assertEquals(enc1, enc2)
        assertFalse(auth1 == enc1)
        assertEquals(64, auth1.length)
        assertEquals(64, enc1.length)
        // A different secret derives different subkeys.
        val (auth3, _) = Sync2Keys.derive(Sync2Keys.newSecret())
        assertFalse(auth1 == auth3)
    }

    @Test
    fun `hex round-trips`() {
        val bytes = byteArrayOf(0, 1, 15, 16, 127, -128, -1)
        assertTrue(bytes.contentEquals(Sync2Keys.unhex(Sync2Keys.hex(bytes))))
    }

    @Test
    fun `pin is six digits`() {
        repeat(50) {
            val pin = Sync2Keys.newPin()
            assertEquals(6, pin.length)
            assertTrue(pin.all(Char::isDigit))
        }
    }

    @Test
    fun `protocol version gates at hello`() {
        assertTrue(Sync2Protocol.supported(Sync2Protocol.PROTOCOL_VERSION))
        assertFalse(Sync2Protocol.supported(0))
        assertFalse(Sync2Protocol.supported(Sync2Protocol.PROTOCOL_VERSION + 1))
    }

    @Test
    fun `kind paths and sections round-trip`() {
        for (kind in Sync2Protocol.KINDS) {
            assertEquals(kind, Sync2Protocol.kindOfPath(Sync2Protocol.exportPath(kind)))
            assertEquals(kind, Sync2Protocol.kindOfPath(Sync2Protocol.importPath(kind)))
            val section = Sync2Protocol.sectionFor(kind)!!
            assertEquals(kind, Sync2Protocol.kindFor(section))
        }
        assertEquals(null, Sync2Protocol.kindOfPath("/sync2/sections/nope/export"))
        assertEquals(null, Sync2Protocol.kindOfPath(Sync2Protocol.PATH_HELLO))
        assertEquals(BackupManager.Section.FAVORITES, Sync2Protocol.sectionFor("fav"))
    }

    private fun peer(
        lastSuccessAt: Long = 0,
        lastAttemptAt: Long = 0,
        failures: Int = 0,
    ) = Sync2Peer(
        id = "p1", name = "TV", address = "192.168.1.2", secretStored = "plain:x",
        give = emptySet(), read = emptySet(),
        lastSuccessAt = lastSuccessAt, lastAttemptAt = lastAttemptAt, failures = failures,
    )

    @Test
    fun `never synced peer is due immediately`() {
        assertTrue(sync2IsDue(peer(), nowMs = 1_000_000, gapMs = 6 * 3600_000L))
    }

    @Test
    fun `successful peer rests for the gap`() {
        val p = peer(lastSuccessAt = 1_000_000)
        assertFalse(sync2IsDue(p, nowMs = 1_000_000 + 3_600_000, gapMs = 6 * 3600_000L))
        assertTrue(sync2IsDue(p, nowMs = 1_000_000 + 6 * 3600_000L, gapMs = 6 * 3600_000L))
        // Zero gap (immediately) after a success is due again at once.
        assertTrue(sync2IsDue(p, nowMs = 1_000_001, gapMs = 0))
    }

    @Test
    fun `failures back off and the gap caps the backoff`() {
        val p = peer(lastSuccessAt = 1_000_000, lastAttemptAt = 2_000_000, failures = 2)
        // 15 min * 2 = 30 min after the last attempt.
        assertFalse(sync2IsDue(p, nowMs = 2_000_000 + 29 * 60_000L, gapMs = 7 * 24 * 3600_000L))
        assertTrue(sync2IsDue(p, nowMs = 2_000_000 + 30 * 60_000L, gapMs = 7 * 24 * 3600_000L))
        // With a 20 min gap the cap wins: due exactly at attempt + capped backoff.
        assertFalse(sync2IsDue(p, nowMs = 2_000_000 + 20 * 60_000L - 1, gapMs = 20 * 60_000L))
        assertTrue(sync2IsDue(p, nowMs = 2_000_000 + 20 * 60_000L, gapMs = 20 * 60_000L))
    }

    @Test
    fun `only local-network peers are answered`() {
        listOf("192.168.1.20", "10.0.0.5", "172.16.3.4", "169.254.1.1", "127.0.0.1", "fe80::1", "fd12::1").forEach {
            assertTrue(it, Sync2Server.isLocal(java.net.InetAddress.getByName(it)))
        }
        listOf("8.8.8.8", "100.64.0.1", "2001:4860::8888").forEach {
            assertFalse(it, Sync2Server.isLocal(java.net.InetAddress.getByName(it)))
        }
    }

    @Test
    fun `backoff doubles and caps at a day`() {
        assertEquals(15 * 60_000L, sync2BackoffMs(1))
        assertEquals(30 * 60_000L, sync2BackoffMs(2))
        assertEquals(60 * 60_000L, sync2BackoffMs(3))
        assertEquals(24 * 3600_000L, sync2BackoffMs(30))
    }
}
