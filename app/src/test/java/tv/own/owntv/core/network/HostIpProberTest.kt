package tv.own.owntv.core.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class HostIpProberTest {

    private val ipA = InetAddress.getByName("10.0.0.1")
    private val ipB = InetAddress.getByName("10.0.0.2")
    private val ipC = InetAddress.getByName("10.0.0.3")

    @Test
    fun `probe ranks reachable ips by latency, failed ones go to the tail`() = runTest {
        val prober = HostIpProber(
            hosts = setOf("rutube.ru"),
            resolve = { listOf(ipA, ipB, ipC) },
            probe = { _, ip -> when (ip) { ipA -> 50L; ipB -> 10L; ipC -> null; else -> null } },
            scope = backgroundScope,
        )

        prober.probeAll()

        assertEquals(listOf(ipB, ipA, ipC), prober.order("rutube.ru"))
    }

    @Test
    fun `no ip reachable serves the plain dns order`() = runTest {
        val order = listOf(ipA, ipB)
        val prober = HostIpProber(setOf("h"), { order }, { _, _ -> null }, backgroundScope)

        prober.probeAll()

        assertEquals(order, prober.order("h"))
    }

    @Test
    fun `failed resolve keeps no ranking`() = runTest {
        val prober = HostIpProber(
            setOf("h"),
            resolve = { throw java.io.IOException("dns down") },
            probe = { _, _ -> 1L },
            scope = backgroundScope,
        )

        prober.probeAll()

        assertNull(prober.order("h"))
    }

    @Test
    fun `unknown host is not ranked and not known`() {
        val prober = HostIpProber(
            setOf("rutube.ru"),
            { listOf(ipA) },
            { _, _ -> 1L },
            CoroutineScope(Dispatchers.Unconfined),
        )

        assertTrue(prober.knows("rutube.ru"))
        assertTrue(!prober.knows("other.example"))
        assertNull(prober.order("rutube.ru"))
    }

    @Test
    fun `awaitFirst bounds the wait when no probe has run`() {
        val prober = HostIpProber(
            setOf("h"),
            { listOf(ipA) },
            { _, _ -> awaitCancellation() }, // never answers, so the gate stays closed
            CoroutineScope(Dispatchers.Unconfined),
        )

        val started = System.nanoTime()
        prober.awaitFirst("h", 150)
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 150)
        assertNull(prober.order("h"))

        // The timeout gives up for good (FirstRead's rule) — the second call does not wait again.
        val again = System.nanoTime()
        prober.awaitFirst("h", TimeUnit.SECONDS.toMillis(5))
        assertTrue((System.nanoTime() - again) / 1_000_000 < 1_000)
    }

    @Test
    fun `connect failure of the best ip invalidates and re-probes`() = runTest {
        val latencies = mutableMapOf<InetAddress, Long?>(ipA to 10L, ipB to 50L)
        val prober = HostIpProber(
            setOf("h"),
            { listOf(ipA, ipB) },
            { _, ip -> latencies[ip] },
            // Unconfined: the invalidate-triggered re-probe completes synchronously, no scheduler
            // advancement needed. The probes themselves suspend nowhere.
            CoroutineScope(Dispatchers.Unconfined),
        )

        prober.probeAll()
        assertEquals(listOf(ipA, ipB), prober.order("h"))

        latencies[ipA] = null // the best died
        latencies[ipB] = 10L
        prober.onConnectFailed("h", ipA)

        // ipA comes back dead → tail; ipB is the only reachable one.
        assertEquals(listOf(ipB, ipA), prober.order("h"))
    }

    @Test
    fun `connect failure of a tail ip leaves the ranking alone`() = runTest {
        val prober = HostIpProber(
            setOf("h"),
            { listOf(ipA, ipB) },
            { _, ip -> if (ip == ipA) 10L else 50L },
            CoroutineScope(Dispatchers.Unconfined),
        )

        prober.probeAll()
        val ranked = prober.order("h")

        prober.onConnectFailed("h", ipB) // not the best — expected to fail, already at the tail

        assertEquals(ranked, prober.order("h"))
    }

    @Test
    fun `connect failure without a resolved ip or on another host is ignored`() = runTest {
        val prober = HostIpProber(setOf("h"), { listOf(ipA) }, { _, _ -> 10L }, CoroutineScope(Dispatchers.Unconfined))

        prober.probeAll()
        prober.onConnectFailed("h", null) // proxy-level or DNS-level failure
        prober.onConnectFailed("other", ipA)

        assertEquals(listOf(ipA), prober.order("h"))
    }

    @Test
    fun `connect failure while the host is fully down does not storm re-probes`() = runTest {
        // Pass 1 probes both IPs dead (rankedUsable=false, plain DNS order served); later passes
        // would rank ipB — so a re-probe would be visible in the order.
        val pass = java.util.concurrent.atomic.AtomicInteger(0)
        val prober = HostIpProber(
            setOf("h"),
            { listOf(ipA, ipB) },
            { _, ip -> if (pass.incrementAndGet() <= 2) null else if (ip == ipB) 5L else null },
            CoroutineScope(Dispatchers.Unconfined),
        )

        prober.probeAll()
        assertEquals(listOf(ipA, ipB), prober.order("h")) // plain order, nothing reachable

        // The host is down: every connect failure says so, and none may start a re-probe.
        prober.onConnectFailed("h", ipA)
        prober.onConnectFailed("h", ipA)

        assertEquals(listOf(ipA, ipB), prober.order("h"))
    }

    @Test
    fun `recovery re-probe runs once the cooldown passes`() = runTest {
        val pass = java.util.concurrent.atomic.AtomicInteger(0)
        var clockNs = 1_000_000_000L
        val prober = HostIpProber(
            setOf("h"),
            { listOf(ipA, ipB) },
            { _, ip -> if (pass.incrementAndGet() <= 2) null else if (ip == ipB) 5L else null },
            CoroutineScope(Dispatchers.Unconfined),
            now = { clockNs },
        )

        prober.probeAll()
        assertEquals(listOf(ipA, ipB), prober.order("h")) // down: plain order

        // Within the cooldown a lookup does not re-probe; past it, one does and the ranking returns.
        prober.awaitFirst("h", 10)
        assertEquals(listOf(ipA, ipB), prober.order("h"))

        clockNs += HostIpProber.RECOVERY_REPROBE_MS * 1_000_000
        prober.awaitFirst("h", 10)
        assertEquals(listOf(ipB, ipA), prober.order("h"))
    }
}

class ProbeHostsTest {

    @Test
    fun `parse reads hosts, trims and lowercases, skips blanks`() {
        assertEquals(
            setOf("a.com", "b.org"),
            ProbeHosts.parse("""{"hosts":["a.com", " b.org ", "", "  "]}"""),
        )
    }

    @Test
    fun `malformed json means no probing`() {
        assertEquals(emptySet<String>(), ProbeHosts.parse("{"))
        assertEquals(emptySet<String>(), ProbeHosts.parse("[]"))
        assertEquals(emptySet<String>(), ProbeHosts.parse("{}"))
        assertEquals(emptySet<String>(), ProbeHosts.parse("""{"hosts":null}"""))
    }
}
