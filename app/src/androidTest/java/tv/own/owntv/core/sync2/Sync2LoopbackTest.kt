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
import org.junit.Assert.assertTrue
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
 * Covers the agreed ceremony and policy: PIN pairing with give-all/read-none defaults, a pass
 * whose pushes are refused section-by-section (403), then accepted once the ticks allow, a pull
 * refusal recorded on the pulling side, and unpair dissolving both records.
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

            // B passes: nothing to pull (read=none); pushes refused by A section-by-section
            // (A reads nothing from B) — recorded, not a failure.
            val outcomeDefault = engineB.pass(peerOnB.id)
            assertEquals(Sync2PassOutcome.SUCCESS, outcomeDefault)
            val afterDefault = storeB.peer(peerOnB.id)!!
            assertEquals(Sync2Protocol.KINDS.toSet(), afterDefault.refusedPush)

            // A ticks read=all, B ticks read=all: pushes land; B pulls A's favorites back (empty is fine).
            storeA.setTicks(peerOnA.id, Sync2Protocol.KINDS.toSet(), Sync2Protocol.KINDS.toSet())
            engineB.setTicks(peerOnB.id, Sync2Protocol.KINDS.toSet(), Sync2Protocol.KINDS.toSet())
            assertEquals(Sync2PassOutcome.SUCCESS, engineB.pass(peerOnB.id))

            // A stops giving history: B's pull of history is refused by section, favorites still flow.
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
}
