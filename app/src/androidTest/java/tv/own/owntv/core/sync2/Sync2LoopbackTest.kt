package tv.own.owntv.core.sync2

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.sync.local.LocalSyncDiscovery

/**
 * Two simulated televisions in one process: side A runs the real server on the loopback sync2
 * port, side B runs the real engine against it — separate stores, separate identities and secrets,
 * one shared BackupManager (the catalogue on this device; merging into it is harmless).
 *
 * Covers the agreed ceremony and policy: PIN pairing with give-all/read-none defaults, a pull-only
 * pass whose sections are refused section-by-section (403) when the owner's give ticks forbid them,
 * the unchanged-checksum skip on a repeat pass, and unpair dissolving both records.
 */
@RunWith(AndroidJUnit4::class)
class Sync2LoopbackTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun tempStore(name: String): Sync2PeerStore {
        val dir = File(context.cacheDir, "sync2-test-$name").apply { mkdirs() }
        val ds = PreferenceDataStoreFactory.create(produceFile = { File(dir, "store.preferences_pb") })
        return Sync2PeerStore(context, ds)
    }

    @Test
    fun pairPassRefusalsAndUnpair() = runBlocking {
        val backups = GlobalContext.get().get<BackupManager>()
        val storeA = tempStore("a")
        val storeB = tempStore("b")
        val pinSession = Sync2PinSession()
        val locks = Sync2Locks()
        val discoveryA = LocalSyncDiscovery(context, Sync2Protocol.SERVICE_TYPE)
        val discoveryB = LocalSyncDiscovery(context, Sync2Protocol.SERVICE_TYPE)
        // Each simulated television gets its own cache subtree, like real separate devices.
        val cacheA = File(context.cacheDir, "sync2-a").apply { mkdirs() }
        val cacheB = File(context.cacheDir, "sync2-b").apply { mkdirs() }
        val serverA = Sync2Server(
            store = storeA,
            backups = backups,
            locks = locks,
            discovery = discoveryA,
            deviceName = { "TV-A" },
            pinSession = pinSession,
            cacheDir = { cacheA },
        )
        val engineA = Sync2Engine(storeA, backups, Sync2Client(), locks, discoveryA, pinSession, { "TV-A" }, { cacheA })
        val engineB = Sync2Engine(storeB, backups, Sync2Client(), locks, discoveryB, Sync2PinSession(), { "TV-B" }, { cacheB })

        serverA.watch()
        try {
            // Pairing session on A: PIN up, B pairs with it.
            val pin = engineA.newPairingPin()
            withTimeout(10_000) {
                while (!serverA.listening.value) kotlinx.coroutines.delay(100)
            }
            val peerOnB = engineB.pair("127.0.0.1", Sync2Protocol.PORT, pin)
            val peerOnA = storeA.current().single()
            assertEquals(storeA.selfId(), peerOnB.id)
            assertEquals(storeB.selfId(), peerOnA.id)
            // Agreed defaults on both sides: give everything, read nothing.
            assertEquals(Sync2Protocol.KINDS.toSet(), peerOnB.give)
            assertTrue(peerOnB.read.isEmpty())
            assertEquals(Sync2Protocol.KINDS.toSet(), peerOnA.give)
            assertTrue(peerOnA.read.isEmpty())

            // Pull-only pass with read=none: nothing fetched, no hashes recorded, still SUCCESS.
            val outcomeDefault = engineB.pass(peerOnB.id)
            assertEquals(Sync2PassOutcome.SUCCESS, outcomeDefault)
            assertTrue(storeB.peer(peerOnB.id)!!.appliedHashes.isEmpty())

            // B reads everything (A gives everything by default): B pulls all sections from A
            // and records the applied payload checksum per kind.
            engineB.setTicks(peerOnB.id, Sync2Protocol.KINDS.toSet(), Sync2Protocol.KINDS.toSet())
            assertEquals(Sync2PassOutcome.SUCCESS, engineB.pass(peerOnB.id))
            val afterPull = storeB.peer(peerOnB.id)!!
            assertEquals(Sync2Protocol.KINDS.toSet(), afterPull.appliedHashes.keys)
            assertTrue(afterPull.appliedHashes.values.all { it.isNotBlank() })

            // Second pass with no changes anywhere: conditional pull answers unchanged for
            // every section — outcome stays SUCCESS and the recorded hashes do not move.
            assertEquals(Sync2PassOutcome.SUCCESS, engineB.pass(peerOnB.id))
            assertEquals(afterPull.appliedHashes, storeB.peer(peerOnB.id)!!.appliedHashes)

            // A stops giving history: B's pull of history is refused by section (403 recorded
            // as a refusal, not a failure); the other sections stay unchanged.
            storeA.setTicks(peerOnA.id, setOf("fav", "order", "prog"), Sync2Protocol.KINDS.toSet())
            assertEquals(Sync2PassOutcome.SUCCESS, engineB.pass(peerOnB.id))
            val afterRefusal = storeB.peer(peerOnB.id)!!
            assertTrue("his" in afterRefusal.refusedPull)

            // Unpair from B dissolves both records.
            engineB.unpair(peerOnB.id)
            assertTrue(storeB.current().isEmpty())
            withTimeout(5_000) {
                while (storeA.current().isNotEmpty()) kotlinx.coroutines.delay(100)
            }
            assertTrue(storeA.current().isEmpty())
        } finally {
            engineA.closePairingPin()
            discoveryA.stopAdvertising()
            discoveryB.stopAdvertising()
            File(context.cacheDir, "sync2-test-a").deleteRecursively()
            File(context.cacheDir, "sync2-test-b").deleteRecursively()
            File(context.cacheDir, "sync2-a").deleteRecursively()
            File(context.cacheDir, "sync2-b").deleteRecursively()
            File(context.cacheDir, "sync2").deleteRecursively()
        }
    }

    /**
     * A television must never offer or accept itself: on the shared loopback address A and B are
     * told apart by identity from hello, not by IP. A's own probe hides A, B still sees A as a
     * stranger, A's engine refuses to pair with A before the PIN trade, and A's server refuses a
     * direct pair request carrying A's own id — no peer rows filed either way.
     */
    @Test
    fun selfPairingRefusedAndProbeHidesSelf() = runBlocking {
        val backups = GlobalContext.get().get<BackupManager>()
        val storeA = tempStore("self-a")
        val storeB = tempStore("self-b")
        val pinSession = Sync2PinSession()
        val locks = Sync2Locks()
        val discoveryA = LocalSyncDiscovery(context, Sync2Protocol.SERVICE_TYPE)
        val discoveryB = LocalSyncDiscovery(context, Sync2Protocol.SERVICE_TYPE)
        val cacheA = File(context.cacheDir, "sync2-self-a").apply { mkdirs() }
        val cacheB = File(context.cacheDir, "sync2-self-b").apply { mkdirs() }
        val serverA = Sync2Server(
            store = storeA,
            backups = backups,
            locks = locks,
            discovery = discoveryA,
            deviceName = { "TV-A" },
            pinSession = pinSession,
            cacheDir = { cacheA },
        )
        val engineA = Sync2Engine(storeA, backups, Sync2Client(), locks, discoveryA, pinSession, { "TV-A" }, { cacheA })
        val engineB = Sync2Engine(storeB, backups, Sync2Client(), locks, discoveryB, Sync2PinSession(), { "TV-B" }, { cacheB })

        serverA.watch()
        try {
            val pin = engineA.newPairingPin()
            withTimeout(10_000) {
                while (!serverA.listening.value) kotlinx.coroutines.delay(100)
            }
            // Same loopback address: A hides itself, B classifies A as a stranger by identity.
            assertNull(engineA.probe("127.0.0.1"))
            val seenByB = engineB.probe("127.0.0.1")
            assertNotNull(seenByB)
            assertEquals(storeA.selfId(), seenByB!!.deviceId)
            assertEquals(Sync2FoundKind.STRANGER, seenByB.kind)

            // Engine-side refusal before the PIN is traded.
            runCatching { engineA.pair("127.0.0.1", Sync2Protocol.PORT, pin) }
                .exceptionOrNull().let { e ->
                    assertTrue(e is Sync2HttpException)
                    assertEquals(Sync2Protocol.REASON_SELF_PAIRING, (e as Sync2HttpException).reason)
                }
            // Server-side refusal for a direct self-pair request (legacy/foreign client).
            try {
                Sync2Client().pair("127.0.0.1", Sync2Protocol.PORT, pin, "TV-A", storeA.selfId())
                fail("server accepted a self-pairing")
            } catch (e: Sync2HttpException) {
                assertEquals(403, e.code)
                assertEquals(Sync2Protocol.REASON_SELF_PAIRING, e.reason)
            }
            assertTrue(storeA.current().isEmpty())
            assertTrue(storeB.current().isEmpty())
        } finally {
            engineA.closePairingPin()
            discoveryA.stopAdvertising()
            discoveryB.stopAdvertising()
            File(context.cacheDir, "sync2-test-self-a").deleteRecursively()
            File(context.cacheDir, "sync2-test-self-b").deleteRecursively()
            File(context.cacheDir, "sync2-self-a").deleteRecursively()
            File(context.cacheDir, "sync2-self-b").deleteRecursively()
            File(context.cacheDir, "sync2").deleteRecursively()
        }
    }
}
