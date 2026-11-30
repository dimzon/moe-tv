package tv.own.owntv.core.network

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Protocol
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * The shipped probe list: the hosts whose IPs get ranked at startup. Lives in
 * `assets/probe_hosts.json` (a plain `{ "hosts": [...] }` array) — data, not code, so adding a
 * host never touches a Kotlin file. Mirrors [tv.own.owntv.core.sync.ChannelRenameSeeds]' rules:
 * read once per process, and a missing or malformed file means NO probing, never a crash.
 *
 * Today the list is the RuTube chain only: `rutube.ru` (catalogue, EPG, play/options),
 * `bl.rutube.ru` (the HLS edge the play/options response mints) and `pic.rtbcdn.ru` (logos).
 */
object ProbeHosts {
    private const val TAG = "ProbeHosts"
    const val ASSET = "probe_hosts.json"

    /** Reads the asset once per process. A missing or malformed file means NO probing, never a crash. */
    fun load(context: Context): Set<String> =
        runCatching {
            parse(context.assets.open(ASSET).bufferedReader().use { it.readText() })
        }.getOrElse {
            Log.w(TAG, "$ASSET unreadable — shipping no host probing", it)
            emptySet()
        }

    /** `{ "hosts": ["a", …] }`. Malformed means empty; hosts are trimmed and lowercased, blanks skipped. */
    fun parse(json: String): Set<String> = try {
        val hosts = JSONObject(json).optJSONArray("hosts") ?: return emptySet()
        val out = LinkedHashSet<String>(hosts.length())
        for (i in 0 until hosts.length()) {
            val host = hosts.optString(i).trim().lowercase()
            if (host.isNotEmpty()) out.add(host)
        }
        out
    } catch (e: org.json.JSONException) {
        Log.w(TAG, "probe host list is malformed — shipping no host probing")
        emptySet()
    }
}

/**
 * Latency ranking of the well-known hosts' IPs, served through [DnsConfigHolder.dns].
 *
 * A provider's edge domain answers with several A records, and an ISP can blackhole one of them
 * while the others work fine (forum-reported: bl.rutube.ru's 91.221.164.55 dying at the first hop).
 * The system DNS then hands out the dead IP on some lookups and playback fails with no pattern.
 * At startup the prober resolves each listed host through the very DNS the app uses
 * ([DnsConfigHolder.resolveBase] — custom UDP / DoH / system), probes every IP — TCP connect to :443
 * plus a TLS handshake carrying the host's SNI, so a DPI reset after the ClientHello also reads as
 * dead — and ranks the survivors by measured latency. [DnsConfigHolder.dns] serves known hosts in
 * that order: the fastest working IP is tried first and the dead one ends up at the tail, where
 * OkHttp's own alternate-route retry reaches it only after every better IP failed too.
 *
 * The ranking is deliberately not a hard pin. A failed IP is kept at the tail as a spare route, and
 * the whole order is thrown away the moment the current best fails to connect
 * ([ProberFailoverListener]) — until the fresh ranking lands, lookups fall through to the plain
 * resolver path, which is exactly the pre-feature behavior this ranking exists to improve.
 */
class HostIpProber(
    /** Hosts to rank. Empty = the feature is off (missing or malformed asset). */
    private val hosts: Set<String>,
    /** Where A records come from: the holder's own resolution path, so a user's custom DNS counts. */
    private val resolve: (String) -> List<InetAddress>,
    /** One probe: measured latency in ms, or null when the IP is unusable. Swappable for tests. */
    private val probe: suspend (host: String, ip: InetAddress) -> Long?,
    /** Where invalidate-triggered re-probes run (IO). */
    private val scope: CoroutineScope,
    /** Monotonic clock for the re-probe cooldowns; swappable for tests. */
    private val now: () -> Long = System::nanoTime,
) {

    private class HostState {
        /** Opened once a probe attempt ended — ranked set, or the resolve/probe failed. See [awaitFirst]. */
        val firstProbed = CountDownLatch(1)

        /** Best IPs first, then the failed ones in their original DNS order. Null = nothing ranked yet. */
        @Volatile
        var ranked: List<InetAddress>? = null

        /**
         * True when the last probe found at least one reachable IP — i.e. the order in [ranked]
         * carries probe information worth re-ranking on a failure. False (probe found nothing, or
         * never ran) means [ranked] is just the plain DNS order: a connect failure then says "the
         * host is down", and invalidating again would only start a re-probe storm.
         */
        @Volatile
        var rankedUsable: Boolean = false

        /** When the last probe attempt ended (monotonic); 0 = never probed. */
        @Volatile
        var lastProbeAt: Long = 0

        /** Collapses concurrent invalidate/recovery requests for this host into one re-probe. */
        val reprobing = AtomicBoolean(false)
    }

    private val states = ConcurrentHashMap<String, HostState>()
    private val probing = AtomicBoolean(false)

    fun knows(host: String): Boolean = host in hosts

    /** The ranked order for [host], or null while nothing is ranked (no probe, failed, or re-probing). */
    fun order(host: String): List<InetAddress>? = states[host]?.ranked

    /**
     * Bounded wait for the first probe of [host] — called on OkHttp threads only (the Dns path),
     * never on main, so the very first tune benefits from the ranking instead of stumbling over a
     * dead IP. On a timeout the gate gives up for good, FirstRead's rule: a stuck probe costs one
     * wait, and a ranking that lands later still applies to the following lookups. A host that was
     * never probed starts its probe here — the startup kick is an optimization, not a requirement.
     *
     * A host whose last probe found nothing reachable gets one recovery re-probe per
     * [RECOVERY_REPROBE_MS]: while it is down this serves the plain DNS order like before the
     * feature, and the moment the network returns, the ranking comes back without an app restart.
     */
    fun awaitFirst(host: String, timeoutMs: Long) {
        if (!knows(host)) return
        if (states[host] == null) {
            stateFor(host)
            ensureProbing()
        }
        val state = states[host]!!
        val latch = state.firstProbed
        if (latch.count == 0L) {
            maybeReprobe(host, state)
            return
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "$host not probed after ${timeoutMs}ms — going on unranked")
            latch.countDown()
        }
    }

    /**
     * Probes every listed host once. The IPs inside a host probe in parallel, the hosts too — a
     * dead IP costs its own [PROBE_TIMEOUT_MS], never the sum.
     */
    suspend fun probeAll() {
        if (hosts.isEmpty()) return
        coroutineScope { hosts.map { async { probeHost(it) } }.awaitAll() }
    }

    /**
     * Drops [host]'s ranking and re-probes it in the background. Until the fresh ranking lands,
     * lookups fall through to the plain resolver path — the dead IP is back in play for a few
     * seconds, but so is every alternative the DNS knows, and the re-probe re-legates it.
     * Concurrent requests collapse into one re-probe per host.
     */
    fun invalidate(host: String) {
        val state = states[host] ?: return
        state.ranked = null
        launchProbe(host, state)
    }

    /**
     * The connect to [host]'s current best IP failed (from [ProberFailoverListener]). Only the
     * best's death hurts: a tail IP failing was already expected — it failed the probe — and a
     * proxy-level or DNS-level failure arrives here with a different address. When the served
     * order carries no probe information ([HostState.rankedUsable] false — the probe found
     * nothing reachable), the failure just says "the host is down": invalidating again would
     * re-probe forever, once per retry, until the network itself changes.
     */
    fun onConnectFailed(host: String, ip: InetAddress?) {
        val state = states[host] ?: return
        val ranked = state.ranked ?: return
        if (ip == null || ranked.firstOrNull() != ip) return
        if (!state.rankedUsable) return
        Log.w(TAG, "best $ip of $host failed to connect — re-probing")
        invalidate(host)
    }

    /** One recovery re-probe per [RECOVERY_REPROBE_MS] for a host the last probe could not reach. */
    private fun maybeReprobe(host: String, state: HostState) {
        if (state.rankedUsable) return
        if (state.lastProbeAt != 0L && now() - state.lastProbeAt < RECOVERY_REPROBE_MS * 1_000_000) return
        launchProbe(host, state)
    }

    private fun launchProbe(host: String, state: HostState) {
        if (!state.reprobing.compareAndSet(false, true)) return
        scope.launch {
            try {
                probeHost(host)
            } catch (e: Exception) {
                Log.w(TAG, "re-probe $host failed", e)
            } finally {
                state.reprobing.set(false)
            }
        }
    }

    /** One background probe pass for the whole list, no matter how many callers asked for it. */
    fun ensureProbing() {
        if (!probing.compareAndSet(false, true)) return
        scope.launch {
            try {
                probeAll()
            } catch (e: Exception) {
                Log.w(TAG, "host probe failed", e)
            } finally {
                probing.set(false)
            }
        }
    }

    private suspend fun probeHost(host: String) {
        val state = stateFor(host)
        try {
            val addresses = runCatching { resolve(host) }.getOrElse { e ->
                Log.w(TAG, "resolve $host failed — keeping no ranking", e)
                return
            }
            if (addresses.isEmpty()) {
                Log.w(TAG, "resolve $host returned no addresses — keeping no ranking")
                return
            }
            val probed = coroutineScope { addresses.map { ip -> async { ip to probe(host, ip) } }.awaitAll() }
            val reachable = probed.filter { it.second != null }.sortedBy { it.second!! }.map { it.first }
            state.ranked = if (reachable.isEmpty()) {
                addresses
            } else {
                reachable + addresses.filter { it !in reachable }
            }
            state.rankedUsable = reachable.isNotEmpty()
            if (reachable.isEmpty()) {
                Log.w(TAG, "probe $host: 0/${addresses.size} IPs reachable — serving the plain DNS order")
            } else {
                Log.d(TAG, "probe $host: ${reachable.size}/${addresses.size} reachable, best=${reachable.first().hostAddress}")
            }
        } finally {
            state.lastProbeAt = now()
            state.firstProbed.countDown()
        }
    }

    private fun stateFor(host: String): HostState {
        val existing = states[host]
        if (existing != null) return existing
        val created = HostState()
        // ConcurrentHashMap's own putIfAbsent (Java 5 API), not the Map default (API 24+).
        return states.putIfAbsent(host, created) ?: created
    }

    companion object {
        private const val TAG = "HostIpProber"

        /** How long a lookup may wait for the very first probe of a host it cares about. */
        const val PROBE_GATE_MS = 3_000L

        /** One IP's connect+handshake budget; dead IPs cost this much each, in parallel. */
        const val PROBE_TIMEOUT_MS = 2_000L

        const val PROBE_PORT = 443

        /**
         * How long a host the last probe found unreachable goes without another recovery re-probe.
         * While down, lookups serve the plain DNS order; this only bounds how often a lookup
         * quietly checks whether the host is back, so the ranking returns without an app restart.
         */
        const val RECOVERY_REPROBE_MS = 60_000L

        /**
         * The production probe: TCP connect to :443 with [timeoutMs], then a TLS handshake over the
         * same socket through [sslFactory] — the same roots the app's clients trust — with the
         * host's name for SNI. Returns the wall latency in ms, or null when any step failed. A null
         * [sslFactory] degrades to a TCP-only probe.
         */
        fun tcpTlsProbe(sslFactory: SSLSocketFactory?, timeoutMs: Long = PROBE_TIMEOUT_MS): suspend (String, InetAddress) -> Long? =
            { host, ip ->
                withContext(Dispatchers.IO) {
                    val started = System.nanoTime()
                    var sock: Socket? = null
                    try {
                        val plain = Socket()
                        sock = plain
                        plain.connect(InetSocketAddress(ip, PROBE_PORT), timeoutMs.toInt())
                        // createSocket's declared return type is Socket; the object is always an
                        // SSLSocket when the factory is a real one.
                        val ssl = sslFactory?.createSocket(plain, host, PROBE_PORT, true) as? SSLSocket
                        if (ssl != null) {
                            sock = ssl
                            ssl.soTimeout = timeoutMs.toInt()
                            ssl.startHandshake()
                        }
                        (System.nanoTime() - started) / 1_000_000
                    } catch (e: Exception) {
                        null
                    } finally {
                        runCatching { sock?.close() }
                    }
                }
            }
    }
}

/**
 * Feeds connection failures of the singleton client (and every client derived from it) to the
 * prober: when the currently-best IP of a ranked host fails to connect, its ranking is dropped and
 * re-probed. Deliberately narrow — a failure of a tail IP, of an unranked host, or one where the
 * socket address never resolved leaves the ranking alone.
 */
class ProberFailoverListener(private val prober: HostIpProber?) : EventListener() {
    override fun connectFailed(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
        iose: IOException,
    ) {
        val p = prober ?: return
        val host = call.request().url.host
        if (!p.knows(host)) return
        p.onConnectFailed(host, inetSocketAddress.address)
    }
}
