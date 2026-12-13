package tv.own.owntv.core.sync2

import android.util.Log
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.sync.local.LocalSyncDiscovery

/** The open PIN session of the pairing ceremony: the server accepts pair requests only while set. */
class Sync2PinSession {
    val pin = MutableStateFlow<String?>(null)
}

/** What one pass with a peer came to — the runner's bookkeeping and the UI's wording share this. */
enum class Sync2PassOutcome { SUCCESS, BUSY, UNREACHABLE, UNPAIRED, UNSUPPORTED, FAILED }

/** Classification of a reachable sync2 speaker found by scan/probe. */
enum class Sync2FoundKind { KNOWN, KNOWN_UNVERIFIED, STRANGER, UNSUPPORTED }

data class Sync2Found(
    val address: String,
    val deviceId: String,
    val name: String,
    val protocol: Int,
    val kind: Sync2FoundKind,
)

/** The gap that governs [peer]'s due-ness: its own pull frequency when set, else [defaultGapMs]. */
fun sync2EffectiveGapMs(peer: Sync2Peer, defaultGapMs: Long): Long =
    if (peer.pullGapMs >= 0) peer.pullGapMs else defaultGapMs

/**
 * Whether a peer is due a pass: never synced ⇒ due; failures back off exponentially (15 min
 * doubled, capped at [MAX_BACKOFF_MS] and by the success gap when there is one); after a success
 * the peer rests for [gapMs].
 */
fun sync2IsDue(peer: Sync2Peer, nowMs: Long, gapMs: Long): Boolean {
    if (peer.lastSuccessAt == 0L && peer.failures == 0) return true
    if (peer.failures > 0) {
        val cap = if (gapMs > 0) minOf(gapMs, MAX_BACKOFF_MS) else MAX_BACKOFF_MS
        val backoff = sync2BackoffMs(peer.failures).coerceAtMost(cap)
        return nowMs >= peer.lastAttemptAt + backoff
    }
    return nowMs >= peer.lastSuccessAt + gapMs
}

fun sync2BackoffMs(failures: Int): Long {
    var backoff = 15 * 60_000L
    repeat((failures - 1).coerceAtLeast(0)) { backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS) }
    return backoff.coerceAtMost(MAX_BACKOFF_MS)
}

private const val MAX_BACKOFF_MS = 24 * 3600_000L

/**
 * The rewritten sync engine: pairing, per-peer passes gated by each peer's own give/read ticks
 * (a refusal is an outcome, not a failure), scan-and-recognise discovery, and the due-bookkeeping.
 * One pass = pull what this device reads, then push what this device gives — both directions ride
 * the same pairing, there is no second ceremony for the way back.
 */
class Sync2Engine(
    private val store: Sync2PeerStore,
    private val backups: BackupManager,
    private val client: Sync2Client,
    private val locks: Sync2Locks,
    private val discovery: LocalSyncDiscovery,
    private val pinSession: Sync2PinSession,
    private val deviceName: () -> String,
    private val cacheDir: () -> File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Opens a pairing session: a fresh PIN the far user must present. Shown on this screen only. */
    fun newPairingPin(): String {
        val pin = Sync2Keys.newPin()
        pinSession.pin.value = pin
        return pin
    }

    fun closePairingPin() {
        pinSession.pin.value = null
    }

    /** Pairs with the device at [address] presenting [pin] (read off its screen). Defaults: give all, read none. */
    suspend fun pair(address: String, port: Int, pin: String): Sync2Peer {
        val selfId = store.selfId()
        // Never pair with ourselves: scan already filters self out, but a stale found row or a
        // manually typed own address must not reach the PIN trade either.
        val preHello = runCatching { client.hello(address, port) }.getOrNull()
        if (preHello != null && preHello.deviceId == selfId) {
            throw Sync2HttpException(403, Sync2Protocol.REASON_SELF_PAIRING)
        }
        val secret = client.pair(address, port, pin, deviceName(), selfId)
        val peer = Sync2Peer(
            id = selfIdOf(address, port, secret),
            name = address,
            address = address,
            port = port,
            secretStored = store.wrapSecret(secret),
            give = Sync2Protocol.KINDS.toSet(),
            read = emptySet(),
            pairedAt = clock(),
        )
        // The far side files us under our announced id; we file it under its hello id — ask once.
        val hello = runCatching { client.hello(address, port) }.getOrNull()
        val named = peer.copy(
            id = hello?.deviceId?.takeIf { it.isNotBlank() } ?: peer.id,
            name = hello?.name?.takeIf { it.isNotBlank() } ?: peer.name,
        )
        if (named.id == selfId) {
            throw Sync2HttpException(403, Sync2Protocol.REASON_SELF_PAIRING)
        }
        store.put(named)
        return named
    }

    private suspend fun selfIdOf(address: String, port: Int, secret: String): String =
        runCatching { client.whoami(address, port, store.selfId(), secret) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

    /** Replaces a peer's give/read ticks (restricted to known kinds). */
    suspend fun setTicks(peerId: String, give: Set<String>, read: Set<String>) {
        store.setTicks(peerId, give.intersect(Sync2Protocol.KINDS.toSet()), read.intersect(Sync2Protocol.KINDS.toSet()))
    }

    /** Dissolves the pairing on both ends (best effort on the wire, always locally). */
    suspend fun unpair(peerId: String) {
        val peer = store.peer(peerId) ?: return
        val secret = store.secretOf(peer)
        if (secret != null) {
            runCatching { client.unpair(peer.address, peer.port, store.selfId(), secret) }
                .onFailure { Log.w(TAG, "unpair notice to ${peer.name} failed", it) }
        }
        store.remove(peerId)
    }

    /** One bidirectional pass with [peerId]: pulls what we read, pushes what we give. */
    suspend fun pass(peerId: String): Sync2PassOutcome {
        val peer = store.peer(peerId) ?: return Sync2PassOutcome.UNPAIRED
        if (peer.broken) return Sync2PassOutcome.UNPAIRED
        if (!locks.tryLock(peerId)) return Sync2PassOutcome.BUSY
        val refusedPull = mutableSetOf<String>()
        val refusedPush = mutableSetOf<String>()
        var failure: Sync2PassOutcome? = null
        var broken = false
        try {
            val secret = store.secretOf(peer)
            if (secret == null) {
                broken = true
                failure = Sync2PassOutcome.UNPAIRED
            } else {
                val encKey = Sync2Keys.encKey(secret)
                val selfId = store.selfId()
                val reached = reach(peer, secret)
                if (reached is Reach.Gone) {
                    // The identified peer rejected our signature: it dissolved the pairing on its
                    // side. The row stays (badged broken) instead of vanishing silently.
                    broken = true
                    failure = Sync2PassOutcome.UNPAIRED
                } else if (reached is Reach.Unreachable) {
                    failure = Sync2PassOutcome.UNREACHABLE
                } else {
                    val address = (reached as Reach.Found).address
                    // Pull first (what we read), then push (what we give) — receive-then-send as before.
                    for (kind in Sync2Protocol.KINDS) {
                        if (kind !in peer.read) continue
                        val section = Sync2Protocol.sectionFor(kind) ?: continue
                        val file = File(cacheDir(), "sync2").apply { mkdirs() }
                            .let { File(it, "${UUID.randomUUID()}.own") }
                        try {
                            client.exportKind(address, peer.port, selfId, secret, kind, file)
                            backups.import(file, setOf(section), encKey, BackupManager.ImportMode.MERGE)
                                .getOrThrow()
                        } catch (e: Sync2SectionRefused) {
                            refusedPull += kind
                        } catch (e: Sync2HttpException) {
                            when (e.code) {
                                401 -> { broken = true; failure = Sync2PassOutcome.UNPAIRED }
                                409 -> failure = Sync2PassOutcome.BUSY
                                else -> failure = Sync2PassOutcome.FAILED
                            }
                            break
                        } catch (e: Exception) {
                            Log.w(TAG, "sync2 pull failed kind=$kind", e)
                            failure = Sync2PassOutcome.FAILED
                            break
                        } finally {
                            file.delete()
                        }
                    }
                    if (failure == null) {
                        for (kind in Sync2Protocol.KINDS) {
                            if (kind !in peer.give) continue
                            val section = Sync2Protocol.sectionFor(kind) ?: continue
                            try {
                                val file = exportSectionFile(backups, cacheDir, section, encKey)
                                client.importKind(address, peer.port, selfId, secret, kind, file)
                            } catch (e: Sync2SectionRefused) {
                                refusedPush += kind
                            } catch (e: Sync2HttpException) {
                                failure = when (e.code) {
                                    401 -> Sync2PassOutcome.UNPAIRED.also { broken = true }
                                    409 -> Sync2PassOutcome.BUSY
                                    else -> Sync2PassOutcome.FAILED
                                }
                                break
                            } catch (e: Exception) {
                                Log.w(TAG, "sync2 push failed kind=$kind", e)
                                failure = Sync2PassOutcome.FAILED
                                break
                            }
                            // The export folder is deliberately not deleted here: it lives in the
                            // app cache the system purges, and recursive deletes raced the next
                            // export's mkdirs in the loopback test (ENOENT on writeAtomically).
                        }
                    }
                }
            }
        } finally {
            locks.unlock(peerId)
        }
        val outcome = failure ?: Sync2PassOutcome.SUCCESS
        // A skipped (busy) pass records nothing — neither a failure nor a success stamp.
        if (outcome != Sync2PassOutcome.BUSY) {
            store.recordOutcome(
                peerId, clock(),
                success = outcome == Sync2PassOutcome.SUCCESS,
                refusedPull = refusedPull,
                refusedPush = refusedPush,
                broken = broken,
            )
        }
        return outcome
    }

    /** Passes with every due peer. Tried from the lifecycle/network triggers. */
    suspend fun runDue() {
        val defaultGapMs = store.gapMs.first()
        val now = clock()
        for (peer in store.current()) {
            if (!sync2IsDue(peer, now, sync2EffectiveGapMs(peer, defaultGapMs))) continue
            pass(peer.id)
        }
    }

    /** The peer's own pull frequency when set, else the store-wide default. */
    suspend fun setPullGap(peerId: String, gapMs: Long) {
        store.setPullGap(peerId, gapMs)
    }

    /** Where a reach attempt landed: proven at an address, dissolved there, or not found anywhere. */
    private sealed interface Reach {
        data class Found(val address: String) : Reach

        /** The peer was identified by deviceId but rejected our signature: it no longer knows us. */
        data object Gone : Reach

        /** Nobody answered anywhere — the peer is off, or the network is. */
        data object Unreachable : Reach
    }

    /**
     * Proves the peer at its stored address (signed whoami); on any failure re-finds it by
     * deviceId (mDNS, then subnet sweep) and refreshes the stored address. A 401 from whoever
     * owns the old address is **not** treated as "peer says unpaired" on its own — only the
     * identified peer rejecting our signature counts as Gone (the legacy runner deleted
     * pairings for exactly that stale-address answer).
     */
    private suspend fun reach(peer: Sync2Peer, secret: String): Reach {
        val selfId = store.selfId()
        try {
            client.whoami(peer.address, peer.port, selfId, secret)
            return Reach.Found(peer.address)
        } catch (e: Sync2HttpException) {
            if (e.code == 409) throw e // busy is an outcome, not a wrong address
            // 401/403 from the stored address: fall through to re-discovery by identity.
        } catch (_: Exception) {
            // Connection failure: the address may simply be stale. Re-find by id below.
        }
        val found = withTimeoutOrNull(REDISCOVER_TIMEOUT_MS) {
            discovery.discover().first { it.deviceId == peer.id }
        }?.let { it.address to it.port }
            ?: findBySweep(peer.id) ?: return Reach.Unreachable
        return try {
            client.whoami(found.first, found.second, selfId, secret)
            store.updateAddress(peer.id, found.first, found.second)
            Reach.Found(found.first)
        } catch (e: Sync2HttpException) {
            if (e.code == 409) throw e
            Reach.Gone
        } catch (_: Exception) {
            Reach.Unreachable
        }
    }

    /**
     * Subnet sweep looking for one identity: ARP neighbours first, then our own /24 slice(s),
     * hello-only until the id matches. The unsigned-tolerant fallback for when mDNS is dead
     * (guest Wi-Fi AP isolation, docker bridges) — a moved television must be findable again.
     */
    private suspend fun findBySweep(deviceId: String): Pair<String, Int>? {
        val targets = LinkedHashSet<String>()
        arpNeighbours().forEach { targets += it }
        subnetHosts().forEach { targets += it }
        val gate = Semaphore(SCAN_PARALLELISM)
        val hit = targets.map { address ->
            scope.async {
                gate.withPermit {
                    val hello = withTimeoutOrNull(SCAN_PROBE_TIMEOUT_MS) {
                        runCatching { client.hello(address, Sync2Protocol.PORT) }.getOrNull()
                    }
                    if (hello != null && hello.deviceId == deviceId) address else null
                }
            }
        }.awaitAll().firstOrNull { it != null }
        return hit?.let { it to Sync2Protocol.PORT }
    }

    /** One address, classified (the Add-by-IP path). Null when nothing sync2 answers there. */
    suspend fun probe(address: String, port: Int = Sync2Protocol.PORT): Sync2Found? =
        classify(address, port)

    /**
     * Finds sync2 speakers around us: mDNS quick pass plus a bounded handshake sweep of our own
     * subnet (ARP neighbours first). Every answer is classified — known-and-proven (address gets
     * refreshed), known-but-unproven, stranger, or an unsupported protocol speaking on our port.
     */
    suspend fun scan(): List<Sync2Found> {
        val found = LinkedHashMap<String, Sync2Found>()
        val known = store.current().associateBy { it.id }
        val mdns = withTimeoutOrNull(MDNS_GATHER_MS) {
            val list = mutableListOf<Pair<String, Int>>()
            discovery.discover().collect { d -> list += d.address to d.port }
            list
        } ?: emptyList()
        val targets = LinkedHashSet<Pair<String, Int>>()
        mdns.forEach { targets += it }
        arpNeighbours().forEach { targets += it to Sync2Protocol.PORT }
        subnetHosts().forEach { targets += it to Sync2Protocol.PORT }
        val gate = Semaphore(SCAN_PARALLELISM)
        val results = targets.map { (address, port) ->
            scope.async {
                gate.withPermit {
                    withTimeoutOrNull(SCAN_PROBE_TIMEOUT_MS) { classify(address, port) }
                }
            }
        }.awaitAll().filterNotNull()
        for (f in results) {
            found[f.address] = f
            if (f.kind == Sync2FoundKind.KNOWN) {
                store.updateAddress(f.deviceId, f.address)
            }
        }
        return found.values.toList()
    }

    private suspend fun classify(address: String, port: Int): Sync2Found? {
        val hello = runCatching { client.hello(address, port) }.getOrNull() ?: return null
        if (hello.deviceId.isBlank()) return null
        // Ourselves: our own listener answers on our own subnet/mDNS too. Identity, not address,
        // decides — the same TV may sit on several interfaces and the address may drift.
        if (hello.deviceId == store.selfId()) return null
        if (!Sync2Protocol.supported(hello.protocol)) {
            return Sync2Found(address, hello.deviceId, hello.name, hello.protocol, Sync2FoundKind.UNSUPPORTED)
        }
        val peer = store.peer(hello.deviceId) ?: return Sync2Found(address, hello.deviceId, hello.name, hello.protocol, Sync2FoundKind.STRANGER)
        val secret = store.secretOf(peer)
        val proven = secret != null && runCatching {
            client.whoami(address, port, store.selfId(), secret)
        }.isSuccess
        return Sync2Found(
            address, hello.deviceId, hello.name, hello.protocol,
            if (proven) Sync2FoundKind.KNOWN else Sync2FoundKind.KNOWN_UNVERIFIED,
        )
    }

    /** Own site-local IPv4 subnets' host addresses, capped at [MAX_SWEEP_HOSTS]. */
    private fun subnetHosts(): List<String> {
        val hosts = LinkedHashSet<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                for (addr in iface.inetAddresses) {
                    val ip = addr as? Inet4Address ?: continue
                    if (!ip.isSiteLocalAddress) continue
                    val prefix = iface.interfaceAddresses.firstOrNull { it.address == ip }?.networkPrefixLength?.toInt() ?: 24
                    hosts += subnetOf(ip, prefix)
                    if (hosts.size >= MAX_SWEEP_HOSTS) return hosts.toList()
                }
            }
        }
        return hosts.toList()
    }

    private fun subnetOf(ip: Inet4Address, prefix: Int): List<String> {
        val bits = prefix.coerceIn(8, 32)
        val raw = ip.address
        val network = ByteArray(4) { i -> (raw[i].toInt() and (if (i < bits / 8) 0xff else if (i == bits / 8) (0xff shl (8 - bits % 8)) and 0xff else 0)).toByte() }
        val hostBits = 32 - bits
        val count = if (hostBits >= 24) MAX_SWEEP_HOSTS else (1 shl hostBits)
        val base = ((network[0].toInt() and 0xff) shl 24) or ((network[1].toInt() and 0xff) shl 16) or
            ((network[2].toInt() and 0xff) shl 8) or (network[3].toInt() and 0xff)
        val own = ((raw[0].toInt() and 0xff) shl 24) or ((raw[1].toInt() and 0xff) shl 16) or
            ((raw[2].toInt() and 0xff) shl 8) or (raw[3].toInt() and 0xff)
        // Sweep our own /24 slice first when the subnet is larger, then outward neighbours.
        val sliceStart = if (bits < 24) own and 0xffffff00.toInt() else base
        val sliceCount = if (bits < 24) 256 else count
        return (0 until sliceCount).map { off ->
            val v = sliceStart + off
            listOf((v ushr 24) and 0xff, (v ushr 16) and 0xff, (v ushr 8) and 0xff, v and 0xff)
                .joinToString(".")
        }.filter { it != "0.0.0.0" }
    }

    /** Neighbour addresses from the kernel ARP table (best effort; absent on some builds). */
    private fun arpNeighbours(): List<String> = runCatching {
        File("/proc/net/arp").readLines().drop(1).mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            val ip = parts.getOrNull(0)
            val mac = parts.getOrNull(3)
            ip?.takeIf { it.contains('.') && mac != null && mac != "00:00:00:00:00:00" }
        }
    }.getOrDefault(emptyList())

    private companion object {
        const val TAG = "Sync2Engine"
        const val REDISCOVER_TIMEOUT_MS = 3_000L
        const val MDNS_GATHER_MS = 2_500L
        const val SCAN_PROBE_TIMEOUT_MS = 1_500L
        const val SCAN_PARALLELISM = 24
        const val MAX_SWEEP_HOSTS = 512
    }
}

/**
 * One pass with a paired device at a time, on this device — whichever side started it. A second
 * one (this device's runner, or the other device's request) finds it taken and is answered "busy".
 * (Moved here from the legacy auto-sync transfer; the lock discipline is unchanged.)
 */
class Sync2Locks {
    // newKeySet() is Java 8 / API 24; desugaring does not cover it and this must still run on API 23.
    private val held: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    fun tryLock(deviceId: String): Boolean = held.add(deviceId)

    fun unlock(deviceId: String) {
        held.remove(deviceId)
    }
}

/** What another device calls this one: the name the user gave it, else its make and model. */
fun localDeviceName(context: android.content.Context): String {
    val configured = runCatching {
        android.provider.Settings.Global.getString(context.contentResolver, android.provider.Settings.Global.DEVICE_NAME)
    }.getOrNull()
    return configured?.takeIf { it.isNotBlank() } ?: "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
}

/**
 * Exports one section into a fresh temp folder and returns the file (its parent is the folder to
 * delete afterwards). One retry with a recreated folder: a write once lost a race against a
 * concurrent temp-folder cleanup on a shared cache directory — cheap insurance on slow storage.
 */
internal suspend fun exportSectionFile(
    backups: BackupManager,
    cacheDir: () -> File,
    section: BackupManager.Section,
    encKey: String,
): File {
    var last: java.io.FileNotFoundException? = null
    repeat(3) { attempt ->
        val folder = File(cacheDir(), "sync2/${UUID.randomUUID()}")
        folder.mkdirs()
        try {
            return File(backups.export(folder, setOf(section), encKey, recordAsBackup = false).getOrThrow())
        } catch (e: java.io.FileNotFoundException) {
            last = e
            kotlinx.coroutines.delay(120L * (attempt + 1))
        }
    }
    throw last!!
}
