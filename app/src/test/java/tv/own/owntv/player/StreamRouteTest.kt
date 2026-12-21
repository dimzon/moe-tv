package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which media source opens a live load — [LivePreviewEngine.routeFor].
 *
 * RuTube's resolver mints an HLS manifest URL; anything without the HLS signal falls back to the
 * progressive extractor path.
 */
class StreamRouteTest {

    @Test
    fun `no hls signal stays on the progressive fallback`() {
        assertEquals(StreamRoute.PROGRESSIVE, LivePreviewEngine.routeFor(inferredHls = false))
    }

    @Test
    fun `an inferred m3u8 url routes to hls`() {
        assertEquals(StreamRoute.HLS, LivePreviewEngine.routeFor(inferredHls = true))
    }

    @Test
    fun `each route reports its own format label`() {
        assertEquals("HLS", StreamRoute.HLS.formatLabel)
        assertEquals("MPEG-TS", StreamRoute.PROGRESSIVE.formatLabel)
    }

    @Test
    fun `the format labels are distinct`() {
        assertEquals(StreamRoute.entries.size, StreamRoute.entries.map { it.formatLabel }.toSet().size)
    }

    @Test
    fun `all routes are reachable`() {
        assertEquals(
            setOf(StreamRoute.PROGRESSIVE, StreamRoute.HLS),
            setOf(
                LivePreviewEngine.routeFor(inferredHls = false),
                LivePreviewEngine.routeFor(inferredHls = true),
            ),
        )
    }
}
