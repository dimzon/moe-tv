package tv.own.owntv.core.sync2

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONObject
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.companion.CompanionHttpProtocol
import tv.own.owntv.core.sync.local.LocalAutoSyncAuth
import tv.own.owntv.core.sync.local.LocalSyncDiscovery

/**
 * The rewritten sync listener: one port ([Sync2Protocol.PORT]), signed requests only past the
 * unsigned identification hello, per-section give/read enforced here with an explicit
 * `section-not-granted` 403 (the peer's ticks are this device's own policy for what leaves it —
 * a refusal is an answer, not a transport failure).
 *
 * Listens whenever at least one peer is paired; the watcher retries a busy port instead of
 * giving up until the condition toggles (the legacy listener's trap).
 */
class Sync2Server(
    private val store: Sync2PeerStore,
    private val backups: BackupManager,
    private val locks: Sync2Locks,
    private val discovery: LocalSyncDiscovery,
    private val deviceName: () -> String,
    /** The open pairing session: while it holds a PIN the listener is up even before any peer exists. */
    private val pinSession: Sync2PinSession,
    private val cacheDir: () -> File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val verifier = LocalAutoSyncAuth.Verifier(clock)
    private val slowdown = LocalAutoSyncAuth.Slowdown()
    private val inFlight = Semaphore(MAX_IN_FLIGHT)

    private val up = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = up.asStateFlow()

    @Volatile private var socket: ServerSocket? = null
    @Volatile private var watching = false
    private var watchJob: Job? = null
    private var pairFailures = 0
    private var pairLockedUntilMs = 0L

    /** Follows peer existence and the pairing session; once per process. */
    fun watch() {
        if (watching) return
        watching = true
        watchJob = scope.launch {
            kotlinx.coroutines.flow.combine(store.peers, pinSession.pin) { peers, pin ->
                peers.isNotEmpty() || pin != null
            }.collect { wanted ->
                if (wanted) scope.launch { openWithRetry() } else close()
            }
        }
    }

    private suspend fun openWithRetry() {
        while (socket == null) {
            val bound = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(Sync2Protocol.PORT))
                }
            }.getOrElse {
                Log.w(TAG, "sync2 listener could not bind port ${Sync2Protocol.PORT} — retrying", it)
                delay(BIND_RETRY_MS)
                if (store.current().isEmpty() && pinSession.pin.value == null) return
                continue
            }
            socket = bound
            up.value = true
            Log.i(TAG, "sync2 listener up on ${Sync2Protocol.PORT}")
            // Accept first, announce second: registerService is a binder call that can block on
            // some ROMs, and it must never hold the accept loop hostage (measured: bound socket,
            // no answers, on a recreated redroid).
            scope.launch { acceptLoop(bound) }
            discovery.advertise(deviceName(), Sync2Protocol.PORT, store.selfId())
            return
        }
    }

    private fun close() {
        val open = socket ?: return
        socket = null
        up.value = false
        discovery.stopAdvertising()
        runCatching { open.close() }
        Log.i(TAG, "sync2 listener down")
    }

    private suspend fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            if (!inFlight.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            scope.launch {
                try {
                    client.use { handle(it) }
                } catch (e: IOException) {
                    Log.w(TAG, "sync2 request dropped: ${e.javaClass.simpleName}")
                } finally {
                    inFlight.release()
                }
            }
        }
    }

    private enum class Route { HELLO, PAIR, WHOAMI, UNPAIR, EXPORT, IMPORT }

    private suspend fun handle(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val peerAddr = client.inetAddress
        val address = peerAddr.hostAddress.orEmpty()
        if (!isLocal(peerAddr)) return refuse(client, 403, Sync2Protocol.REASON_NOT_LAN)
        val input = BufferedInputStream(client.getInputStream())
        val line = readLine(input) ?: return
        val parts = line.split(' ')
        if (parts.size < 3) return refuse(client, 400, Sync2Protocol.REASON_BAD_REQUEST)
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?')
        val headers = HashMap<String, String>()
        var headerLines = 0
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            if (++headerLines > MAX_HEADERS) return refuse(client, 400, Sync2Protocol.REASON_BAD_REQUEST)
            val colon = h.indexOf(':')
            if (colon > 0) headers[h.substring(0, colon).trim().lowercase()] = h.substring(colon + 1).trim()
        }

        val kind = Sync2Protocol.kindOfPath(path)
        val route = routeOf(method, path, kind)
            ?: return refuse(client, 404, "not-found")

        if (route == Route.HELLO) {
            return send(
                client, 200,
                JSONObject()
                    .put("protocol", Sync2Protocol.PROTOCOL_VERSION)
                    .put("device", store.selfId())
                    .put("name", deviceName())
                    .put("port", Sync2Protocol.PORT),
            )
        }

        val body = CompanionHttpProtocol.readBodyBytes(input, headers, CompanionHttpProtocol.maxBodyBytes(path))
            ?: return refuse(client, 413, "too-large")

        if (route == Route.PAIR) return handlePair(client, address, headers, body)

        // Everything past pairing is signed with the caller's pairing secret (derived auth key
        // only — the secret itself never travels).
        slowdown.delayFor(address).takeIf { it > 0 }?.let { delay(it) }
        val caller = headers[LocalAutoSyncAuth.HEADER_DEVICE].orEmpty()
        val peer = store.peer(caller)
        val secret = peer?.let { store.secretOf(it) }
        val verdict = verifier.verify(
            secret = secret?.let { Sync2Keys.authKey(it) },
            method = method,
            path = path,
            time = headers[LocalAutoSyncAuth.HEADER_TIME]?.toLongOrNull() ?: 0L,
            nonce = headers[LocalAutoSyncAuth.HEADER_NONCE].orEmpty(),
            body = body,
            signature = headers[LocalAutoSyncAuth.HEADER_SIGNATURE].orEmpty(),
        )
        if (verdict != LocalAutoSyncAuth.Verdict.OK) {
            slowdown.failed(address)
            return refuse(
                client,
                when (verdict) {
                    LocalAutoSyncAuth.Verdict.STALE, LocalAutoSyncAuth.Verdict.REPLAY -> 400
                    else -> 401
                },
                if (verdict == LocalAutoSyncAuth.Verdict.STALE || verdict == LocalAutoSyncAuth.Verdict.REPLAY) {
                    Sync2Protocol.REASON_BAD_REQUEST
                } else {
                    Sync2Protocol.REASON_UNPAIRED
                },
            )
        }
        slowdown.succeeded(address)
        val callerPeer = peer ?: return refuse(client, 401, Sync2Protocol.REASON_UNPAIRED)
        if (callerPeer.address != address) store.updateAddress(callerPeer.id, address)

        when (route) {
            Route.WHOAMI -> send(client, 200, JSONObject().put("device", store.selfId()))
            Route.UNPAIR -> {
                store.remove(callerPeer.id)
                send(client, 200, JSONObject().put("ok", true))
            }
            Route.EXPORT -> {
                val section = Sync2Protocol.sectionFor(kind!!)!!
                if (kind !in callerPeer.give) {
                    return refuse(client, 403, Sync2Protocol.REASON_SECTION_NOT_GRANTED, kind)
                }
                withLock(client, callerPeer.id) {
                    val encKey = Sync2Keys.encKey(secret!!)
                    // The export folder is left for the system cache purge (see Sync2Engine):
                    // recursive deletes here raced the peer's next export in shared-cache tests.
                    val file = exportSectionFile(backups, cacheDir, section, encKey)
                    sendBytes(client, 200, "application/octet-stream", file.readBytes())
                }
            }
            Route.IMPORT -> {
                val section = Sync2Protocol.sectionFor(kind!!)!!
                if (kind !in callerPeer.read) {
                    return refuse(client, 403, Sync2Protocol.REASON_SECTION_NOT_GRANTED, kind)
                }
                withLock(client, callerPeer.id) {
                    val dir = File(cacheDir(), "sync2").apply { mkdirs() }
                    val file = File(dir, "${UUID.randomUUID()}.own")
                    try {
                        file.writeBytes(body)
                        val items = backups.import(
                            file, setOf(section), Sync2Keys.encKey(secret!!), BackupManager.ImportMode.MERGE,
                        ).getOrThrow().items
                        store.recordOutcome(callerPeer.id, clock(), success = true)
                        send(client, 200, JSONObject().put("items", items))
                    } finally {
                        file.delete()
                    }
                }
            }
            else -> refuse(client, 404, "not-found")
        }
    }

    private suspend fun handlePair(client: Socket, address: String, headers: Map<String, String>, body: ByteArray) {
        val expectedPin = pinSession.pin.value
        if (expectedPin == null) return refuse(client, 409, Sync2Protocol.REASON_NO_HOSTING)
        if (clock() < pairLockedUntilMs) return refuse(client, 403, Sync2Protocol.REASON_BAD_PIN)
        val given = headers[Sync2Protocol.HEADER_PIN].orEmpty()
        val matches = MessageDigest.isEqual(
            given.toByteArray(Charsets.UTF_8),
            expectedPin.toByteArray(Charsets.UTF_8),
        )
        if (!matches) {
            slowdown.failed(address)
            pairFailures++
            if (pairFailures >= MAX_PAIR_FAILURES) {
                pairLockedUntilMs = clock() + PAIR_LOCK_MS
                pairFailures = 0
            }
            delay(PAIR_FAIL_DELAY_MS)
            return refuse(client, 401, Sync2Protocol.REASON_BAD_PIN)
        }
        pairFailures = 0
        slowdown.succeeded(address)
        val fields = CompanionHttpProtocol.parseQuery(body.toString(Charsets.UTF_8))
        val callerId = fields["id"]?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        // An old client that still offers itself must not file a peer row for its own host TV.
        if (callerId == store.selfId()) return refuse(client, 403, Sync2Protocol.REASON_SELF_PAIRING)
        val secret = Sync2Keys.newSecret()
        store.put(
            Sync2Peer(
                id = callerId,
                name = fields["name"].orEmpty(),
                address = address,
                secretStored = store.wrapSecret(secret),
                // The agreed defaults for a fresh pairing: give everything, pull nothing yet.
                give = Sync2Protocol.KINDS.toSet(),
                read = emptySet(),
                pairedAt = clock(),
            ),
        )
        send(client, 200, JSONObject().put("secret", secret))
    }

    private suspend fun withLock(client: Socket, peerId: String, block: suspend () -> Unit) {
        if (!locks.tryLock(peerId)) return refuse(client, 409, Sync2Protocol.REASON_BUSY)
        try {
            runCatching { block() }.onFailure {
                Log.w(TAG, "sync2 request failed", it)
                refuse(client, 500, "failed")
            }
        } finally {
            locks.unlock(peerId)
        }
    }

    private fun refuse(client: Socket, code: Int, reason: String, kind: String? = null) {
        val json = JSONObject().put("reason", reason)
        if (kind != null) json.put("kind", kind)
        send(client, code, json)
    }

    private fun send(client: Socket, code: Int, json: JSONObject) =
        sendBytes(client, code, "application/json; charset=utf-8", json.toString().toByteArray(StandardCharsets.UTF_8))

    private fun sendBytes(client: Socket, code: Int, type: String, bytes: ByteArray) {
        runCatching {
            val out = client.getOutputStream()
            out.write("HTTP/1.1 $code ${STATUS[code] ?: "OK"}\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next == -1) return if (buffer.size() == 0) null else buffer.toString(StandardCharsets.UTF_8.name())
            if (next == '\n'.code) break
            if (next != '\r'.code) buffer.write(next)
            if (buffer.size() > MAX_LINE) return null
        }
        return buffer.toString(StandardCharsets.UTF_8.name())
    }

    private fun routeOf(method: String, path: String, kind: String?): Route? = when {
        method == "GET" && path == Sync2Protocol.PATH_HELLO -> Route.HELLO
        method == "POST" && path == Sync2Protocol.PATH_PAIR -> Route.PAIR
        method == "GET" && path == Sync2Protocol.PATH_WHOAMI -> Route.WHOAMI
        method == "POST" && path == Sync2Protocol.PATH_UNPAIR -> Route.UNPAIR
        method == "GET" && kind != null && path == Sync2Protocol.exportPath(kind) -> Route.EXPORT
        method == "POST" && kind != null && path == Sync2Protocol.importPath(kind) -> Route.IMPORT
        else -> null
    }

    companion object {
        const val TAG = "Sync2Server"
        const val MAX_IN_FLIGHT = 4
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_LINE = 8 * 1024
        const val MAX_HEADERS = 64
        const val BIND_RETRY_MS = 30_000L
        const val MAX_PAIR_FAILURES = 10
        const val PAIR_LOCK_MS = 60_000L
        const val PAIR_FAIL_DELAY_MS = 500L

        val STATUS = mapOf(
            200 to "OK", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden",
            404 to "Not Found", 409 to "Conflict", 413 to "Payload Too Large", 500 to "Internal Server Error",
        )

        /** A peer on this network: a private, link-local or loopback address. */
        fun isLocal(address: InetAddress?): Boolean =
            address != null && (address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress ||
                (address !is Inet4Address && isUniqueLocalV6(address)))

        private fun isUniqueLocalV6(address: InetAddress): Boolean = (address.address.firstOrNull()?.toInt()?.and(0xfe)) == 0xfc
    }
}
