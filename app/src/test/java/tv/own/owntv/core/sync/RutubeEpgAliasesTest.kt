package tv.own.owntv.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guide id aliases are shipped as JSON (`src/main/resources/rutube_epg_channel_aliases.json`)
 * and read from the classpath when the guide loads. These tests pin the shipped pairs and the
 * defensive parsing rules; a broken file must mean "no aliases", never a crash.
 */
class RutubeEpgAliasesTest {

    @Test
    fun `the shipped mapping carries the playable-to-guide id pairs`() {
        val aliases = RutubeEpgAliases.load()
        // РЕН ТВ: playable live_smarttv card -> tvbroadcastinfo iframe placeholder that has the guide.
        assertEquals("54395b96ad1a7b49966f46a6eee370a4", aliases["67938d3536450ae8d10f12acee7ffde6"])
        // СТС: same shape.
        assertEquals("ffc110c6785e57f4c329179b555547b4", aliases["895f3379ab9fee679eb088215263b8d7"])
    }

    @Test
    fun `keys and values are normalised and blank or self pairs dropped`() {
        val aliases = RutubeEpgAliases.parse(
            """{" AA ": " BB ", "": "x", "CC": "  ", "DD": "DD", "ee": "FF"}""",
        )
        assertEquals(mapOf("aa" to "bb", "ee" to "ff"), aliases)
    }

    @Test
    fun `malformed json means no aliases`() {
        assertTrue(RutubeEpgAliases.parse("{not json").isEmpty())
    }
}
