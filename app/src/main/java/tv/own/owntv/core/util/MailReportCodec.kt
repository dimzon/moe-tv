package tv.own.owntv.core.util

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * Fits a mailed diagnostic report under the FormSubmit character budget without cutting the newest
 * lines off the end.
 *
 * Reports are mostly repeated diagnostics text, so a large crash report compresses well. The
 * readable crash header/stack stays plain; the `--- live diagnostics ...` tail is zlib-9 compressed,
 * URL-safe base64 encoded and wrapped at 76 columns (safe for HTML `<pre>` and mail clients). If the
 * whole diagnostics tail still does not fit, the oldest lines are dropped first, keeping the newest
 * lines leading up to the failure. The full plain-text report remains on disk for Export.
 */
internal object MailReportCodec {
    const val MAX_CHARS = 14_000
    private const val WRAP_COLUMNS = 76
    private const val DIAGNOSTICS_PREFIX = "--- live diagnostics"
    private const val TRUNCATED_SUFFIX = "\n...[truncated]"

    private const val DIAGNOSTICS_HEADER_PREFIX = "--- live diagnostics (zlib9+base64url, newest "
    private const val WHOLE_HEADER_PREFIX = "--- report (zlib9+base64url, "

    /**
     * [base64Url] is injectable only for JVM tests: `android.util.Base64` is a stub there. Production
     * uses the Android URL-safe encoder (API 23-safe; `java.util.Base64` is API 26+).
     */
    internal fun encodeForMail(
        report: String,
        maxChars: Int = MAX_CHARS,
        base64Url: (ByteArray) -> String = ::androidBase64Url,
    ): String {
        if (report.length <= maxChars) return report

        val diagnosticsAt = lastDiagnosticsStart(report)
        if (diagnosticsAt >= 0) {
            val head = report.substring(0, diagnosticsAt).trimEnd('\n')
            val lines = report.substring(diagnosticsAt).trimEnd('\n').split('\n').drop(1)
            if (lines.isNotEmpty()) {
                fitDiagnostics(head, lines, maxChars, base64Url)?.let { return it }
            }
        }

        // No diagnostics section (or even it did not fit): try the whole report as one compressed
        // envelope. If that is still too large, fall back to the old explicit marker rather than
        // sending a broken compressed stream.
        val whole = buildString {
            append(WHOLE_HEADER_PREFIX)
            append(report.length)
            append(" chars) ---\n")
            append(wrap(base64Url(deflate9(report))))
        }
        if (whole.length <= maxChars) return whole
        val cut = (maxChars - TRUNCATED_SUFFIX.length).coerceAtLeast(0)
        return report.substring(0, cut) + TRUNCATED_SUFFIX
    }

    private fun fitDiagnostics(
        head: String,
        lines: List<String>,
        maxChars: Int,
        base64Url: (ByteArray) -> String,
    ): String? {
        fun candidate(keep: Int): String {
            val encoded = wrap(base64Url(deflate9(lines.takeLast(keep).joinToString("\n"))))
            return buildString {
                if (head.isNotEmpty()) {
                    append(head)
                    append('\n')
                }
                append(DIAGNOSTICS_HEADER_PREFIX)
                append(keep)
                append(" of ")
                append(lines.size)
                append(" lines) ---")
                append('\n')
                append(encoded)
            }
        }

        candidate(lines.size).takeIf { it.length <= maxChars }?.let { return it }
        // A header with zero diagnostics is worse than the whole-report envelope below, so only
        // non-empty tails compete here.
        var low = 1
        var high = lines.size - 1
        var best: String? = null
        while (low <= high) {
            val mid = (low + high) ushr 1
            val text = candidate(mid)
            if (text.length <= maxChars) {
                best = text
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return best
    }

    /**
     * The *last* line that starts a diagnostics block. A playback report may carry a persisted
     * earlier session and the most recent session; compressing from the last one keeps every
     * section readable and compresses only the freshest tail. A crash report has just one.
     */
    private fun lastDiagnosticsStart(report: String): Int {
        var at = report.lastIndexOf(DIAGNOSTICS_PREFIX)
        while (at >= 0) {
            if (at == 0 || report[at - 1] == '\n') return at
            at = report.lastIndexOf(DIAGNOSTICS_PREFIX, at - 1)
        }
        return -1
    }

    private fun deflate9(text: String): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        return try {
            val out = ByteArrayOutputStream()
            DeflaterOutputStream(out, deflater).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun androidBase64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)

    private fun wrap(value: String): String =
        if (value.length <= WRAP_COLUMNS) value else value.chunked(WRAP_COLUMNS).joinToString("\n")
}
