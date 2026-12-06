package tv.own.owntv.core.network

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Thin OkHttp wrapper for fetching source data. [get] streams the response body to
 * a block (so huge payloads are never fully buffered) and always closes the response. A per-source
 * custom User-Agent can be supplied.
 */
class HttpClient(private val client: OkHttpClient) {

    /** Non-2xx response. Thrown before the body block runs, so retrying it never re-emits parsed items. */
    class HttpStatusException(val code: Int, message: String, val body: String? = null) : IOException(message)

    suspend fun <T> get(
        url: String,
        userAgent: String? = null,
        onProgress: ((Long, Long?) -> Unit)? = null,
        maxAttempts: Int = 1,
        headers: Map<String, String> = emptyMap(),
        captureErrorBody: Boolean = false,
        block: suspend (InputStream) -> T,
    ): T = withContext(Dispatchers.IO) {
        val ua = userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            // Caller-supplied identity headers (today: the metadata Worker's x-owntv-key / x-owntv-client).
            // Blank values are dropped so an unconfigured build never sends an empty header.
            .apply { headers.forEach { (name, value) -> if (value.isNotBlank()) header(name, value) } }
            .build()

        val coroutineContext = currentCoroutineContext()
        val startedAt = SystemClock.elapsedRealtime()
        val safeUrl = redactUrl(url)
        val attempts = maxAttempts.coerceAtLeast(1)
        var attempt = 1
        while (attempt <= attempts) {
            coroutineContext.ensureActive()
            val call = client.newCall(request)
            val cancellationHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) call.cancel()
            }
            var responseReceived = false
            Log.d(TAG, "GET start url=$safeUrl ua=${ua.take(48)} attempt=$attempt/$attempts")
            try {
                call.execute().use { response ->
                    responseReceived = true
                    val headersAt = SystemClock.elapsedRealtime()
                    if (!response.isSuccessful) {
                        val errorBody = if (captureErrorBody) {
                            runCatching { response.peekBody(MAX_ERROR_BODY_BYTES).string() }.getOrNull()
                        } else null
                        throw HttpStatusException(response.code, "HTTP ${response.code} for ${redactUrl(url)}", errorBody)
                    }
                    val body = response.body
                    val totalBytes = body.contentLength().takeIf { it >= 0 }
                    // Info, not debug, and deliberately so: release builds strip Log.d, and this one
                    // line is what answers "are we actually getting gzip?" — the question behind a
                    // 73 MB catalogue body that the provider drops four minutes in. It
                    // was debug-level for exactly as long as that question went unanswered.
                    Log.i(
                        TAG,
                        "GET headers url=$safeUrl code=${response.code} contentLength=${totalBytes ?: -1} " +
                            "contentEncoding=${response.header("Content-Encoding").orEmpty()} " +
                            // The one that actually answers the question. OkHttp adds
                            // `Accept-Encoding: gzip` on its own when the caller sets none, and then
                            // *strips* Content-Encoding from the user-facing response after
                            // decompressing — so the field above reads empty whether gzip happened
                            // or not. The network response still carries the wire value.
                            "wireEncoding=${response.networkResponse?.header("Content-Encoding").orEmpty()} " +
                            "transferEncoding=${response.header("Transfer-Encoding").orEmpty()} " +
                            "headersMs=${headersAt - startedAt}",
                    )
                    onProgress?.invoke(0, totalBytes)
                    body.byteStream().withProgress(totalBytes, onProgress, safeUrl).use { input ->
                        return@withContext block(input).also {
                            Log.d(TAG, "GET body done url=$safeUrl totalMs=${SystemClock.elapsedRealtime() - startedAt}")
                        }
                    }
                }
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                // Retry only when the body block never ran: no response at all, or a 5xx/429 status
                // (thrown before the block). Mid-body failures are NOT retried — the block may already
                // have consumed items, and the truncation fallback handles those.
                val retryableStatus = e is HttpStatusException && (e.code in 500..599 || e.code == 429)
                val retrying = (!responseReceived || retryableStatus) && attempt < attempts
                Log.w(
                    TAG,
                    "GET failed url=$safeUrl attempt=$attempt/$attempts totalMs=${SystemClock.elapsedRealtime() - startedAt} " +
                        "message=${e.message}${if (retrying) " retrying" else ""}",
                    e,
                )
                if (!retrying) throw e
            } finally {
                cancellationHook?.dispose()
            }
            delay((RETRY_DELAY_MS * attempt).coerceAtMost(MAX_RETRY_DELAY_MS))
            attempt++
        }
        throw IOException("GET failed for $safeUrl")
    }

    /** Convenience for small responses. */
    suspend fun getText(
        url: String,
        userAgent: String? = null,
        headers: Map<String, String> = emptyMap(),
        captureErrorBody: Boolean = false,
    ): String = get(url, userAgent, headers = headers, captureErrorBody = captureErrorBody) { it.readBytes().decodeToString() }

    companion object {
        private const val TAG = "HttpClient"

        /** Default player-style User-Agent. Overridable per source. */
        const val DEFAULT_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"

        /**
         * The identity to fall back on when a provider refuses [DEFAULT_USER_AGENT] outright.
         *
         * Never the default — a provider may require the default player identity, so this is only
         * reached after that identity has actually been refused.
         */
        const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
        private const val RETRY_DELAY_MS = 750L
        private const val MAX_RETRY_DELAY_MS = 3_000L
        private const val MAX_ERROR_BODY_BYTES = 64_000L

        /** Mask credentials for display (info overlay / logs): query values and credential-bearing
         *  path segments. Safe on free text, not just on a bare URL. */
        fun redactUrl(url: String): String = url
            .replace(QUERY_CREDENTIALS, "$1=***")
            .replace(SIGNED_QUERY_PARAMS, "$1$2=***")
            .replace(PATH_CREDENTIALS, "$1•••/•••/")
            // Short path form with two credential segments followed by a numeric id.
            // A non-credential path of the same shape loses two segments of a log line, never a secret.
            .replace(SHORT_XTREAM_PATH, "$1•••/•••/$2")
            .replace(USERINFO, "$1***@")

        // Compiled once: redactUrl runs on every logged HTTP response and every play() line, several times
        // a second while a live channel plays with detailed logging on.
        // Session credentials in query values must be masked too.
        private val QUERY_CREDENTIALS = Regex("(?i)(username|password|user|pass|token|data|auth|signature|sig|key|mac)=[^&]*")
        // Signed-CDN parameters. RuTube's `s` is a signature with a year-2036 expiry (`e`), so a logged
        // live URL stays playable long after the report is read; `hdnts`/`expires`/`hmac` are the same
        // idea on other CDNs. Anchored to a query separator so a long name merely ending in `s`
        // (`tags=`, `ids=`) keeps its value: unlike [QUERY_CREDENTIALS] these names are too generic to
        // match as a substring.
        private val SIGNED_QUERY_PARAMS = Regex("(?i)([?&;])(s|hdnts|expires|exp|hmac|hash|md5)=[^&;]*")
        // `timeshift` is the catch-up/archive form (/timeshift/user/pass/duration/start/id.ts) — it embeds
        // the same credentials as a live URL, so it must be masked here too.
        private val PATH_CREDENTIALS = Regex("(?i)(://[^/]+/(?:live|movie|series|vod|timeshift)/)([^/]+)/([^/]+)/")
        // Userinfo credentials in a `scheme://user:pass@host` URL (a proxy URL in that shape, or any
        // source URL with embedded creds).
        private val USERINFO = Regex("(?i)(://)([^/@:]+)(:[^/@]*)?@")

        /** Mask a bare hostname for display (logs, errors), as [redactUrl] masks a URL's credentials. */
        fun redactHost(hostname: String): String = "•••"

        private val SHORT_XTREAM_PATH =
            Regex("(://[^/\\s]+/)[^/\\s?#]+/[^/\\s?#]+/(\\d+(?:\\.[A-Za-z0-9]+)?)(?=$|[?#:\\s\"'),;\\]>])")
    }
}

internal fun InputStream.withProgress(
    totalBytes: Long?,
    onProgress: ((Long, Long?) -> Unit)?,
    diagnosticLabel: String? = null,
): InputStream = if (onProgress == null && diagnosticLabel == null) {
    this
} else {
    ProgressInputStream(this, totalBytes, onProgress, diagnosticLabel)
}

private class ProgressInputStream(
    input: InputStream,
    private val totalBytes: Long?,
    private val onProgress: ((Long, Long?) -> Unit)?,
    private val diagnosticLabel: String?,
) : FilterInputStream(input) {
    private val startedAt = SystemClock.elapsedRealtime()
    private var bytesRead = 0L
    private var lastNotifiedBytes = 0L
    private var lastNotifiedAt = 0L
    private var lastDiagnosticBytes = 0L
    private var lastDiagnosticAt = startedAt
    private var readCalls = 0L
    private var readBlockedMs = 0L
    private var maxReadMs = 0L

    // No per-call timing here: a caller reading byte-by-byte would pay two clock syscalls per byte.
    override fun read(): Int {
        val value = super.read()
        if (value >= 0) advance(1)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val started = SystemClock.elapsedRealtime()
        val read = super.read(b, off, len)
        recordRead(SystemClock.elapsedRealtime() - started)
        if (read > 0) advance(read.toLong())
        return read
    }

    override fun close() {
        try {
            super.close()
        } finally {
            notifyProgress(force = true)
        }
    }

    private fun recordRead(durationMs: Long) {
        readCalls++
        readBlockedMs += durationMs
        if (durationMs > maxReadMs) maxReadMs = durationMs
    }

    private fun advance(delta: Long) {
        bytesRead += delta
        notifyProgress()
    }

    private fun notifyProgress(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime() // monotonic — wall clock can jump on NTP sync
        val bytesDelta = bytesRead - lastNotifiedBytes
        val timeDelta = now - lastNotifiedAt
        val complete = totalBytes?.let { bytesRead >= it } == true
        if (!force && bytesDelta < PROGRESS_BYTES_STEP && timeDelta < PROGRESS_MIN_INTERVAL_MS && !complete) return
        lastNotifiedBytes = bytesRead
        lastNotifiedAt = now
        onProgress?.invoke(bytesRead, totalBytes)
        notifyDiagnostics(force)
    }

    private fun notifyDiagnostics(force: Boolean = false) {
        val label = diagnosticLabel ?: return
        val now = SystemClock.elapsedRealtime()
        val bytesDelta = bytesRead - lastDiagnosticBytes
        val timeDelta = now - lastDiagnosticAt
        if (!force && bytesDelta < DIAGNOSTIC_BYTES_STEP && timeDelta < DIAGNOSTIC_MIN_INTERVAL_MS) return
        val kbps = if (timeDelta > 0) bytesDelta * 1000 / timeDelta / 1024 else 0
        Log.d(
            "HttpClient",
            "GET body progress url=$label bytes=$bytesRead total=${totalBytes ?: -1} " +
                "deltaBytes=$bytesDelta deltaMs=$timeDelta kbps=$kbps " +
                "readCalls=$readCalls readBlockedMs=$readBlockedMs maxReadMs=$maxReadMs " +
                "elapsedMs=${now - startedAt}",
        )
        lastDiagnosticBytes = bytesRead
        lastDiagnosticAt = now
    }

    private companion object {
        const val PROGRESS_BYTES_STEP = 256L * 1024L
        const val PROGRESS_MIN_INTERVAL_MS = 150L
        const val DIAGNOSTIC_BYTES_STEP = 2L * 1024L * 1024L
        const val DIAGNOSTIC_MIN_INTERVAL_MS = 5_000L
    }
}
