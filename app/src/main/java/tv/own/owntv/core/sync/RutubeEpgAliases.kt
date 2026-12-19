package tv.own.owntv.core.sync

import android.util.Log
import org.json.JSONObject

/**
 * Playable channel hex videoId → the hex videoId RuTube serves that channel's guide under, for the
 * rare channels where the two ids differ. The pairs live in
 * `src/main/resources/rutube_epg_channel_aliases.json` (a plain `{ channel: source }` object, read
 * from the classpath by [load]) so a new pair is a data edit, not a Kotlin edit.
 *
 * RuTube lists some channels twice: an iframe placeholder in the `tvbroadcastinfo` guide
 * (`origin_type=ifrm`) whose id carries the schedule, and a playable card in the `live_smarttv`
 * feed (`origin_type=rst`) whose id plays but has no guide (`pangolin tvprogram` -> 404). The app
 * drops the iframe placeholder from the catalogue and keeps the playable twin, so [RuTubeEpgSyncer]
 * requests that channel's grid by the source id and writes the rows under the channel id.
 *
 * Deliberately EXPLICIT pairs, no name heuristics: a channel not listed is requested by its own id
 * exactly as before. A missing or malformed file means "no aliases", never a crash.
 */
internal object RutubeEpgAliases {
    private const val TAG = "RutubeEpgAliases"
    const val RESOURCE = "rutube_epg_channel_aliases.json"

    /** Parsed once per process, on the first guide sync. */
    val map: Map<String, String> by lazy { load() }

    fun load(): Map<String, String> {
        val text = runCatching {
            RutubeEpgAliases::class.java.getResourceAsStream("/$RESOURCE")
                ?.bufferedReader()
                ?.use { it.readText() }
        }.getOrNull()
        if (text.isNullOrBlank()) {
            Log.w(TAG, "$RESOURCE unreadable — guide is requested by the channel id only")
            return emptyMap()
        }
        return parse(text)
    }

    /** `{ "<channel hex>": "<guide source hex>" }`; keys/values are trimmed and lowercased. */
    fun parse(json: String): Map<String, String> = runCatching {
        val obj = JSONObject(json)
        val out = LinkedHashMap<String, String>(obj.length())
        for (key in obj.keys()) {
            val channel = key.trim().lowercase()
            val source = obj.optString(key).trim().lowercase()
            if (channel.isNotEmpty() && source.isNotEmpty() && channel != source) out[channel] = source
        }
        out
    }.getOrElse {
        Log.w(TAG, "$RESOURCE malformed — guide is requested by the channel id only")
        emptyMap()
    }
}
