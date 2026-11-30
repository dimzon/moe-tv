package tv.own.owntv.core.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress

class DnsConfigHolderTest {

    @Test
    fun `initial config is available before flow collection`() {
        val selected = DnsConfig(
            enabled = true,
            dohUrl = DohPresets.CLOUDFLARE,
        )

        val holder = DnsConfigHolder(
            configFlow = emptyFlow(),
            initialConfig = selected,
            fallbackToSystem = false,
        )

        assertEquals(selected, holder.snapshot())
    }

    @Test
    fun `strict lookup does not hide a broken custom server with system dns`() {
        val holder = DnsConfigHolder(
            configFlow = emptyFlow(),
            initialConfig = DnsConfig(enabled = true, dohUrl = "not-a-valid-url"),
            fallbackToSystem = false,
        )

        assertThrows(IllegalArgumentException::class.java) {
            holder.dns.lookup("dns.google")
        }
    }

    @Test
    fun `known host is served from the prober ranking before any dns`() {
        val fake = InetAddress.getByAddress(byteArrayOf(10, 1, 2, 3))
        val prober = HostIpProber(
            setOf("bl.rutube.ru"),
            resolve = { listOf(fake) },
            probe = { _, _ -> 5L },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        runBlocking { prober.probeAll() }

        val holder = DnsConfigHolder(
            configFlow = emptyFlow(),
            initialConfig = DnsConfig(enabled = true, dohUrl = "not-a-valid-url"), // would throw on the plain path
            fallbackToSystem = false,
            prober = prober,
        )

        assertEquals(listOf(fake), holder.dns.lookup("bl.rutube.ru"))
    }

    @Test
    fun `unknown host still follows the strict custom-dns path even with a prober`() {
        val prober = HostIpProber(
            setOf("bl.rutube.ru"),
            { listOf() },
            { _, _ -> null },
            CoroutineScope(Dispatchers.Unconfined),
        )
        val holder = DnsConfigHolder(
            configFlow = emptyFlow(),
            initialConfig = DnsConfig(enabled = true, dohUrl = "not-a-valid-url"),
            fallbackToSystem = false,
            prober = prober,
        )

        assertThrows(IllegalArgumentException::class.java) {
            holder.dns.lookup("dns.google")
        }
    }
}
