package tv.own.owntv.core.util

import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.InflaterInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Android Base64 is a stub in JVM tests; inject the platform URL-safe encoder with padding. */
class MailReportCodecTest {

    private val base64Url: (ByteArray) -> String = {
        Base64.getUrlEncoder().encodeToString(it)
    }

    private fun inflateBlock(message: String, headerPrefix: String): String {
        val lines = message.lines()
        val headerAt = lines.indexOfFirst { it.startsWith(headerPrefix) }
        assertTrue("compressed header missing: $headerPrefix", headerAt >= 0)
        val encoded = lines.drop(headerAt + 1).filter(String::isNotBlank).joinToString("")
        val compressed = Base64.getUrlDecoder().decode(encoded)
        return InflaterInputStream(ByteArrayInputStream(compressed)).readBytes().toString(Charsets.UTF_8)
    }

    @Test
    fun `a report under the limit is sent verbatim`() {
        val report = "МОЁ ТВ 1.33 (285)\nAmlogic\nsignature test\n\nstack\n"
        assertEquals(report, MailReportCodec.encodeForMail(report, maxChars = 1_000, base64Url = base64Url))
    }

    @Test
    fun `an oversized report compresses diagnostics and keeps the newest lines`() {
        val head = "МОЁ ТВ 1.33 (285)\nHONOR\nsignature 65c1459c\n\njava.lang.RuntimeException: boom"
        val diagnostics = (1..400).joinToString("\n") { i ->
            "12-24 10:00:${(i % 60).toString().padStart(2, '0')}.000 state_changed " +
                "state=BUFFERING pos=${i * 137} buffered=${i * 29} reconnect=${i % 9}/8"
        }
        val report = "$head\n\n--- live diagnostics leading up to the crash ---\n$diagnostics"
        val encoded = MailReportCodec.encodeForMail(report, maxChars = 1_400, base64Url = base64Url)

        assertTrue(encoded.length <= 1_400)
        assertTrue(encoded.startsWith(head))
        assertTrue(encoded.contains("--- live diagnostics (zlib9+base64url, newest "))

        val decoded = inflateBlock(encoded, "--- live diagnostics (zlib9+base64url")
        val decodedLines = decoded.lines()
        assertTrue(decodedLines.isNotEmpty())
        assertEquals(diagnostics.lines().last(), decodedLines.last())
        assertFalse(decoded.contains("position advanced 0"))
        assertFalse(decodedLines.first().contains("pos=137 "))
        // The base64 payload is wrapped to 76 characters so mail clients cannot break it.
        val payloadStart = encoded.lines().indexOfFirst { it.startsWith("--- live diagnostics (zlib9+base64url") } + 1
        assertTrue(encoded.lines().drop(payloadStart).take(2).all { it.length <= 76 })
    }

    @Test
    fun `a report without diagnostics is compressed as a whole`() {
        val report = buildString {
            append("МОЁ ТВ 1.33 (285)\nstack\n")
            repeat(200) { append("frame-$it at com.example.Something.run(SourceFile:$it)\n") }
        }
        val encoded = MailReportCodec.encodeForMail(report, maxChars = 2_000, base64Url = base64Url)
        assertTrue(encoded.length <= 2_000)
        assertTrue(encoded.startsWith("--- report (zlib9+base64url"))
        assertEquals(report, inflateBlock(encoded, "--- report (zlib9+base64url"))
        val payload = encoded.lines().drop(1)
        assertTrue(payload.all { it.length <= 76 })
        assertTrue(payload.joinToString("").all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '=' })
    }

    @Test
    fun `the newest diagnostics block is compressed and earlier sections stay readable`() {
        val head = "OwnTV 1.33 (285) playback report\n--- live diagnostics (persisted, earlier session) ---\n" +
            (1..40).joinToString("\n") { "earlier-$it state=READY pos=$it" }
        val current = "--- live diagnostics (most recent) ---\n" +
            (1..200).joinToString("\n") { "latest-$it state=BUFFERING pos=${it * 19} buffered=${it * 7}" }
        val report = "$head\n$current"
        val encoded = MailReportCodec.encodeForMail(report, maxChars = 5_000, base64Url = base64Url)
        assertTrue(encoded.length <= 5_000)
        assertTrue(encoded.startsWith(head))
        assertTrue(encoded.contains("--- live diagnostics (zlib9+base64url, newest 200 of 200 lines) ---"))
        assertEquals(current.substringAfter('\n'), inflateBlock(encoded, "--- live diagnostics (zlib9+base64url"))
    }

    @Test
    fun `a huge readable head falls back to the whole report instead of dropping the diagnostics`() {
        val head = "МОЁ ТВ 1.33 (285)\n" + "stack-line\n".repeat(600)
        val diagnostics = "--- live diagnostics leading up to the crash ---\n" + (1..20).joinToString("\n") { "line-$it" }
        val report = "$head$diagnostics"
        val encoded = MailReportCodec.encodeForMail(report, maxChars = 2_000, base64Url = base64Url)
        assertTrue(encoded.length <= 2_000)
        assertTrue(encoded.startsWith("--- report (zlib9+base64url"))
        assertEquals(report, inflateBlock(encoded, "--- report (zlib9+base64url"))
    }
}
