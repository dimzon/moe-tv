package tv.own.owntv.core.sync2

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

/**
 * Cross-device rehearsal, driven from the host shell in two halves (one emulator/container at a
 * time receives one invocation):
 *
 *  - mode=host: opens the pairing PIN session on this device's real engine, writes the PIN to
 *    files/sync2-pin.txt for the shell to read, then stands by holding the server up.
 *  - mode=client: pairs with the host at `-e host=<ip> -e pin=<pin>`, ticks read on, and runs a
 *    pass — pulls land (host gives all by default), pushes are refused by section (host reads
 *    nothing by default) and recorded as such.
 */
@RunWith(AndroidJUnit4::class)
class Sync2CrossDeviceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()

    @Test
    fun hostStandby() = runBlocking {
        if (args.getString("mode") != "host") return@runBlocking
        val engine = GlobalContext.get().get<Sync2Engine>()
        val server = GlobalContext.get().get<Sync2Server>()
        val pin = engine.newPairingPin()
        File(context.filesDir, "sync2-pin.txt").writeText(pin)
        withTimeout(15_000) {
            while (!server.listening.value) delay(100)
        }
        delay(STANDBY_MS)
        engine.closePairingPin()
    }

    @Test
    fun clientPairAndPass() = runBlocking {
        if (args.getString("mode") != "client") return@runBlocking
        val host = args.getString("host") ?: error("missing -e host=")
        val pin = args.getString("pin") ?: error("missing -e pin=")
        val engine = GlobalContext.get().get<Sync2Engine>()
        val store = GlobalContext.get().get<Sync2PeerStore>()

        val peer = engine.pair(host, Sync2Protocol.PORT, pin)
        assertEquals(Sync2Protocol.KINDS.toSet(), peer.give)
        assertTrue(peer.read.isEmpty())

        // Pull everything the host gives (default), push nothing back yet (host reads nothing).
        engine.setTicks(peer.id, Sync2Protocol.KINDS.toSet(), Sync2Protocol.KINDS.toSet())
        val outcome = engine.pass(peer.id)
        assertEquals(Sync2PassOutcome.SUCCESS, outcome)
        val after = store.peer(peer.id)!!
        assertEquals(Sync2Protocol.KINDS.toSet(), after.refusedPush)
        assertTrue(after.refusedPull.isEmpty())
        assertTrue(after.lastSuccessAt > 0)

        engine.unpair(peer.id)
        assertTrue(store.current().none { it.id == peer.id })
    }

    private companion object {
        const val STANDBY_MS = 240_000L
    }
}
