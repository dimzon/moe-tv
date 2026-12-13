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
import tv.own.owntv.core.database.dao.FavoriteDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity

/**
 * Cross-device rehearsal, driven from the host shell one invocation per step (mode arg):
 *
 *  - host: opens the pairing PIN session, writes PIN to files/sync2-pin.txt, stands by.
 *  - paironly: pairs with `-e host=<ip> -e pin=<pin>` (defaults: give all, read none).
 *  - seed: inserts marker favorite+history rows (`-e marker=<name>`).
 *  - check / checkabsent: asserts marker favorite/history presence (`-e marker=`, `-e kind=fav|his`).
 *  - ticks: sets a peer's give/read ticks (`-e peer=<addr-substr|id> -e give=<all|none|csv> -e read=<...>`).
 *  - pass: runs one pass with the peer (`-e peer=`, `-e expect=SUCCESS` optional).
 *  - scanassert: scans and asserts `-e expectId=<deviceId>` is found KNOWN; dumps all found to a file.
 *  - unpair: dissolves the pairing with the peer resolved by `-e peer=`.
 *  - client (legacy single-pair flow): pair + pass + unpair with assertions, used by the first rehearsal.
 */
@RunWith(AndroidJUnit4::class)
class Sync2CrossDeviceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val mode: String? get() = args.getString("mode")

    private fun engine() = GlobalContext.get().get<Sync2Engine>()
    private suspend fun store() = GlobalContext.get().get<Sync2PeerStore>()
    private suspend fun peerBy(ref: String): Sync2Peer =
        store().current().firstOrNull { it.id == ref || it.address.contains(ref) || it.name.contains(ref) }
            ?: error("no peer matching '$ref' in ${store().current().map { it.address }}")

    private fun kindsArg(name: String): Set<String> = when (val v = args.getString(name)) {
        null, "all" -> Sync2Protocol.KINDS.toSet()
        "none", "" -> emptySet()
        else -> v.split(',').map { it.trim() }.filter { it in Sync2Protocol.KINDS }.toSet()
    }

    @Test
    fun hostStandby() = runBlocking {
        if (mode != "host") return@runBlocking
        val engine = engine()
        val server = GlobalContext.get().get<Sync2Server>()
        val pin = engine.newPairingPin()
        File(context.filesDir, "sync2-pin.txt").writeText(pin)
        withTimeout(15_000) {
            while (!server.listening.value) delay(100)
        }
        delay(args.getString("standbyMs")?.toLongOrNull() ?: STANDBY_MS)
        engine.closePairingPin()
    }

    @Test
    fun pairOnly() = runBlocking {
        if (mode != "paironly") return@runBlocking
        val host = args.getString("host") ?: error("missing -e host=")
        val pin = args.getString("pin") ?: error("missing -e pin=")
        val peer = engine().pair(host, Sync2Protocol.PORT, pin)
        File(context.filesDir, "sync2-peer.txt").writeText("${peer.id} ${peer.address}")
        assertEquals(Sync2Protocol.KINDS.toSet(), peer.give)
        assertTrue(peer.read.isEmpty())
    }

    @Test
    fun seed() = runBlocking {
        if (mode != "seed") return@runBlocking
        val marker = args.getString("marker") ?: error("missing -e marker=")
        // A real catalogue channel: synthetic remoteIds stay in the resolver's pending store by
        // design (the channel does not exist here), which would make propagation unprovable.
        val channel = GlobalContext.get().get<tv.own.owntv.core.database.dao.ChannelDao>()
            .snapshotAll(1).firstOrNull() ?: error("catalogue empty — let the app sync first")
        val now = System.currentTimeMillis()
        GlobalContext.get().get<FavoriteDao>().add(FavoriteEntity(channel.remoteId, now))
        GlobalContext.get().get<HistoryDao>().insert(WatchHistoryEntity(channel.remoteId, now, "dev-$marker"))
        File(context.filesDir, "sync2-marker-$marker.txt").writeText(channel.remoteId)
    }

    @Test
    fun check() = runBlocking {
        if (mode != "check" && mode != "checkabsent") return@runBlocking
        val marker = args.getString("marker") ?: error("missing -e marker=")
        val kind = args.getString("kind") ?: "both"
        val wantPresent = mode == "check"
        if (kind == "fav" || kind == "both") {
            val rid = args.getString("rid") ?: error("missing -e rid= for fav check")
            val present = GlobalContext.get().get<FavoriteDao>().getAllOnce().any { it.itemId == rid }
            assertEquals("favorite rid=$rid present=$present want=$wantPresent", wantPresent, present)
        }
        if (kind == "his" || kind == "both") {
            // History rows are per-device: the seeded row is identified by its device attribution.
            val present = GlobalContext.get().get<HistoryDao>().getAllOnce().any { it.deviceId == "dev-$marker" }
            assertEquals("history dev-$marker present=$present want=$wantPresent", wantPresent, present)
        }
    }

    @Test
    fun ticks() = runBlocking {
        if (mode != "ticks") return@runBlocking
        val peer = peerBy(args.getString("peer") ?: error("missing -e peer="))
        engine().setTicks(peer.id, kindsArg("give"), kindsArg("read"))
    }

    @Test
    fun pass() = runBlocking {
        if (mode != "pass") return@runBlocking
        val peer = peerBy(args.getString("peer") ?: error("missing -e peer="))
        // The app's own starter may be mid-pass with this peer (it fires on foreground): BUSY is
        // a legitimate "try again", not the outcome being asserted.
        var outcome = engine().pass(peer.id)
        var waits = 0
        while (outcome == Sync2PassOutcome.BUSY && waits < 60) {
            delay(500)
            outcome = engine().pass(peer.id)
            waits++
        }
        File(context.filesDir, "sync2-pass.txt").writeText(outcome.name)
        val expect = args.getString("expect") ?: "SUCCESS"
        assertEquals("pass outcome", expect, outcome.name)
    }

    @Test
    fun scanAssert() = runBlocking {
        if (mode != "scanassert") return@runBlocking
        val expectId = args.getString("expectId") ?: error("missing -e expectId=")
        val found = engine().scan()
        File(context.filesDir, "sync2-scan.txt").writeText(
            found.joinToString("\n") { "${it.kind} ${it.deviceId} ${it.name} ${it.address} proto=${it.protocol}" },
        )
        val hit = found.firstOrNull { it.deviceId == expectId }
        assertTrue("expected $expectId KNOWN in scan, got $found", hit != null && hit.kind == Sync2FoundKind.KNOWN)
        assertTrue(
            "scan must never offer ourselves, got $found",
            found.none { it.deviceId == store().selfId() },
        )
    }

    @Test
    fun breakAddress() = runBlocking {
        if (mode != "breakaddr") return@runBlocking
        val peer = peerBy(args.getString("peer") ?: error("missing -e peer="))
        val bogus = args.getString("bogus") ?: "172.17.0.99"
        store().updateAddress(peer.id, bogus, Sync2Protocol.PORT)
    }

    @Test
    fun unpair() = runBlocking {
        if (mode != "unpair") return@runBlocking
        val peer = peerBy(args.getString("peer") ?: error("missing -e peer="))
        engine().unpair(peer.id)
        assertTrue(store().current().none { it.id == peer.id })
    }

    @Test
    fun clientPairAndPass() = runBlocking {
        if (mode != "client") return@runBlocking
        val host = args.getString("host") ?: error("missing -e host=")
        val pin = args.getString("pin") ?: error("missing -e pin=")
        val engine = engine()
        val store = store()

        val peer = engine.pair(host, Sync2Protocol.PORT, pin)
        assertEquals(Sync2Protocol.KINDS.toSet(), peer.give)
        assertTrue(peer.read.isEmpty())

        engine.setTicks(peer.id, Sync2Protocol.KINDS.toSet(), Sync2Protocol.KINDS.toSet())
        assertEquals(Sync2PassOutcome.SUCCESS, engine.pass(peer.id))
        val after = store.peer(peer.id)!!
        // Pull-only: every kind was fetched from the host (its give defaults to all) and the
        // applied checksum per kind was recorded for the unchanged skip on the next pass.
        assertEquals(Sync2Protocol.KINDS.toSet(), after.appliedHashes.keys)
        assertTrue(after.refusedPull.isEmpty())
        assertTrue(after.lastSuccessAt > 0)

        engine.unpair(peer.id)
        assertTrue(store.current().none { it.id == peer.id })
    }

    private companion object {
        const val STANDBY_MS = 240_000L
    }
}
