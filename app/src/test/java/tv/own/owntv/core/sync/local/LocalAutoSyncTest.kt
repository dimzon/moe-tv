package tv.own.owntv.core.sync.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.sync.local.LocalAutoSyncAuth.Verdict

class LocalAutoSyncAuthTest {
    private var now = 1_000_000_000L
    private val secret = "a".repeat(64)
    private val body = "{\"x\":1}".toByteArray()

    private fun signed(nonce: String = "n1", time: Long = now, payload: ByteArray = body) =
        LocalAutoSyncAuth.sign(secret, "POST", "/sync/auto/import", time, nonce, payload)

    @Test
    fun `a request signed with the pairing secret is accepted`() {
        val verifier = LocalAutoSyncAuth.Verifier { now }
        assertEquals(Verdict.OK, verifier.verify(secret, "POST", "/sync/auto/import", now, "n1", body, signed()))
    }

    @Test
    fun `a tampered body, path or secret fails the signature`() {
        val verifier = LocalAutoSyncAuth.Verifier { now }
        assertEquals(Verdict.BAD_SIGNATURE, verifier.verify(secret, "POST", "/sync/auto/import", now, "n1", "{\"x\":2}".toByteArray(), signed()))
        assertEquals(Verdict.BAD_SIGNATURE, verifier.verify(secret, "POST", "/sync/auto/export", now, "n1", body, signed()))
        assertEquals(Verdict.BAD_SIGNATURE, verifier.verify("b".repeat(64), "POST", "/sync/auto/import", now, "n1", body, signed()))
    }

    @Test
    fun `a time more than five minutes off is refused`() {
        val verifier = LocalAutoSyncAuth.Verifier { now }
        val old = now - LocalAutoSyncAuth.WINDOW_MS - 1
        assertEquals(Verdict.STALE, verifier.verify(secret, "POST", "/sync/auto/import", old, "n1", body, signed(time = old)))
        val near = now - LocalAutoSyncAuth.WINDOW_MS + 1_000
        assertEquals(Verdict.OK, verifier.verify(secret, "POST", "/sync/auto/import", near, "n2", body, signed(nonce = "n2", time = near)))
    }

    @Test
    fun `the same nonce twice is a replay`() {
        val verifier = LocalAutoSyncAuth.Verifier { now }
        assertEquals(Verdict.OK, verifier.verify(secret, "POST", "/sync/auto/import", now, "n1", body, signed()))
        assertEquals(Verdict.REPLAY, verifier.verify(secret, "POST", "/sync/auto/import", now, "n1", body, signed()))
    }

    @Test
    fun `an unknown device is refused before anything is checked`() {
        val verifier = LocalAutoSyncAuth.Verifier { now }
        assertEquals(Verdict.UNKNOWN_DEVICE, verifier.verify(null, "POST", "/sync/auto/import", now, "n1", body, signed()))
    }

    @Test
    fun `nonces are random`() {
        assertNotEquals(LocalAutoSyncAuth.newNonce(), LocalAutoSyncAuth.newNonce())
    }

    @Test
    fun `failures slow an address down, up to ten seconds, and a right request clears it`() {
        val slowdown = LocalAutoSyncAuth.Slowdown()
        assertEquals(0L, slowdown.delayFor("10.0.0.2"))
        repeat(3) { slowdown.failed("10.0.0.2") }
        assertEquals(3_000L, slowdown.delayFor("10.0.0.2"))
        assertEquals(0L, slowdown.delayFor("10.0.0.3"))
        repeat(20) { slowdown.failed("10.0.0.2") }
        assertEquals(10_000L, slowdown.delayFor("10.0.0.2"))
        slowdown.succeeded("10.0.0.2")
        assertEquals(0L, slowdown.delayFor("10.0.0.2"))
    }
}
