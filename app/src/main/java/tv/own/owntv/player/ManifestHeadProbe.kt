package tv.own.owntv.player

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import tv.own.owntv.core.network.HttpClient
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Records the head of an HLS playlist body that is not an HLS manifest.
 *
 * The malformed-manifest verdict names no body: "Input does not start with the #EXTM3U header"
 * could be an HTML error page, a JSON refusal, a truncated playlist or an empty answer, and each
 * wants a different answer (re-fetch, back off, or nothing at all). Media3's exception carries only
 * the fact, so the real body is captured here, on the way into the parser, and written to the
 * diagnostics ring that a mailed report exports. Redacted like every URL in a report: a playlist
 * body can carry signed segment URLs, and RuTube's signature stays valid for years.
 *
 * Pass-through only: the bytes the parser sees are exactly the upstream's, unchanged.
 */
internal class ManifestHeadProbe(
    private val upstream: DataSource,
    /** Carries the line into the tune state, so it survives in a persisted event even after the
     *  diagnostics ring has rotated it out (a report exported days later). */
    private val onNotHls: (String) -> Unit = {},
) : DataSource {

    private val head = ByteArrayOutputStream(HEAD_LIMIT)
    private var capturing = false
    private var reported = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val path = dataSpec.uri.path.orEmpty().lowercase()
        capturing = path.endsWith(".m3u8") || path.endsWith(".m3u")
        head.reset()
        reported = false
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = upstream.read(buffer, offset, length)
        if (capturing && !reported) {
            if (read > 0) {
                head.write(buffer, offset, minOf(read, HEAD_LIMIT - head.size()))
                if (head.size() >= HEAD_LIMIT) report()
            } else if (read == -1) {
                report()
            }
        }
        return read
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    private fun report() {
        reported = true
        manifestHeadDiagnostic(head.toByteArray())?.let {
            LiveDiagnosticsLog.event(it)
            onNotHls(it)
        }
    }

    companion object {
        /** Enough for the first line plus a few entries of any refusal page; the ring is line-based. */
        const val HEAD_LIMIT = 512
    }
}

/**
 * The diagnostic line for a playlist body that did not start with `#EXTM3U`, or null when it did.
 *
 * A UTF-8 BOM and leading whitespace are tolerated, because a manifest behind them is still one.
 * Everything else is quoted up to [ManifestHeadProbe.HEAD_LIMIT] bytes and redacted: the point is
 * to tell an HTML stub from a JSON refusal from a truncated playlist in the next report.
 */
internal fun manifestHeadDiagnostic(head: ByteArray): String? {
    if (head.isEmpty()) return "playlist body is empty (0B) - the edge answered with no body"
    val text = String(head, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    if (text.startsWith("#EXTM3U")) return null
    val shown = HttpClient.redactUrl(text.replace(Regex("\\s+"), " ").take(180))
    return "playlist body is not HLS (${head.size}B head): '$shown'"
}
