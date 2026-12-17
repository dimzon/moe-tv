package tv.own.owntv.player

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestHeadProbeTest {

    private fun head(text: String) = text.toByteArray(Charsets.UTF_8)

    @Test
    fun `a real manifest head is not reported`() {
        assertNull(manifestHeadDiagnostic(head("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-STREAM-INF:BANDWIDTH=800000")))
        // A BOM and leading whitespace still leave a manifest.
        assertNull(manifestHeadDiagnostic(head("\uFEFF \r\n#EXTM3U\n#EXT-X-TARGETDURATION:6")))
    }

    @Test
    fun `an HTML stub is quoted and redacted`() {
        val line = manifestHeadDiagnostic(
            head("<html>\r\n<title>403 Forbidden</title>\r\n<a href=\"https://bl.rutube.ru/x/index.m3u8?s=SECRETVALUE&e=2097\">x</a></html>"),
        )
        assertTrue(line, line!!.startsWith("playlist body is not HLS"))
        assertTrue(line, "SECRETVALUE" !in line)
    }

    @Test
    fun `a JSON refusal and a truncated playlist are both caught`() {
        assertTrue(manifestHeadDiagnostic(head("{\"detail\":\"Not found\"}"))!!.startsWith("playlist body is not HLS"))
        assertTrue(manifestHeadDiagnostic(head("#EXTM"))!!.startsWith("playlist body is not HLS"))
    }

    @Test
    fun `an empty body says so`() {
        assertTrue(manifestHeadDiagnostic(ByteArray(0))!!.contains("empty"))
    }
}
