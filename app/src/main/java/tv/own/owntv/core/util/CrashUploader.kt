package tv.own.owntv.core.util

import android.content.Context
import android.util.Log
import org.json.JSONObject
import tv.own.owntv.core.CoreBuildInfo
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Sends the last recorded crash ([CrashRecorder]) to the maintainer through a public FormSubmit
 * endpoint (form-to-email), so a crash on a television in the living room reaches the developer
 * without anyone holding a laptop or opening adb. The endpoint is a hash, not an address — nothing
 * identifying is embedded in the APK.
 *
 * **The email subject carries the app name and version** — the point of the port: the inbox shows
 * which build crashed before the report is even opened. The body is the crash trace.
 *
 * Uploaded once per crash: a sibling marker records the crash file's size+mtime, so relaunching does
 * not re-send the same report. The crash file itself is kept (Settings → Error log → Export still
 * works). Called from `Application.onCreate` on a daemon thread — network is never on the launch path.
 *
 * A survived platform crash ([CrashRecorder.SURVIVED_LINE]) or system-server crash
 * ([CrashRecorder.SYSTEM_SURVIVED_LINE]) is **never mailed**: it is an already diagnosed framework
 * bug that no report can change, so it never reaches the inbox. The record stays on disk and shows
 * up in Error log → Export if a user ever asks about a hiccup.
 *
 * A signature listed in [CrashBlacklist] is also not mailed. Its record stays on disk and is not
 * marked uploaded, so removing the blacklist entry makes that report eligible again.
 *
 * [sendPlaybackLog] uses the very same inbox and JSON shape for a user-triggered report from
 * More → Error log. Nothing is sent on a timer there: the D-pad press is the consent, and the screen
 * shows whether the mail was accepted.
 */
object CrashUploader {
    private const val TAG = "OwnTV-CrashUploader"

    // Maintainer's FormSubmit inbox (the same public hash SmartRuTube reports to). Swap this hash to
    // route МОЁ ТВ crash mail to a dedicated address. Stored rot13-scrambled: a plain strings dump
    // of the APK no longer reveals the form-to-mail URL to scrapers (friction, not security).
    private val ENDPOINT = rot13("uggcf://sbezfhozvg.pb/nwnk/44r36q25sp0o0n147876q92q6807267s")
    // FormSubmit answers only after accepting the mail, and its AJAX endpoint is slow: on 22.12
    // a small probe took 32 s, a full 14 KB playback report took 49 s, and the three reports sent
    // from the X3 reached the inbox 79–108 s after the request. The old 8 s deadline aborted
    // locally while FormSubmit kept going, so the screen said "Couldn't send" although every
    // press was delivered (three copies, three presses). Keep the connect deadline short, but
    // give the server enough time to finish the submission and answer.
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 150_000

    /** Upload a pending, not-yet-sent crash report in the background. Safe to call every launch. */
    fun uploadPending(context: Context) {
        val app = context.applicationContext
        Thread({ runCatching { send(app) }.onFailure { Log.w(TAG, "crash upload skipped: ${it.message}") } }, "crash-upload")
            .apply { isDaemon = true }
            .start()
    }

    private fun send(app: Context) {
        val crash = CrashRecorder.crashFile(app)
        if (!crash.isFile || crash.length() <= 0) return
        val marker = File(crash.parentFile, crash.name + ".uploaded")
        val stamp = "${crash.length()}:${crash.lastModified()}"
        // Already sent this exact crash? Leave it (still exportable), don't re-mail.
        if (marker.isFile && marker.readText() == stamp) return

        val report = CrashRecorder.read(app) ?: return
        // A survived platform or system-server crash is a diagnosed framework bug the report cannot
        // change: it is never mailed. The record stays on disk for manual exports only.
        if (report.contains(CrashRecorder.SURVIVED_LINE) ||
            report.contains(CrashRecorder.SYSTEM_SURVIVED_LINE)
        ) return
        CrashBlacklist.reasonFor(report)?.let { reason ->
            Log.i(TAG, "crash upload suppressed: $reason")
            return
        }
        val signature = report.lineSequence()
            .firstOrNull { it.startsWith("signature ") }
            ?.substringAfter(' ')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "unknown"
        if (!post(app, subject(app, "crash $signature"), report, onBodyWritten = {
                // The mail is on its way as soon as the POST body is out. Persist the marker now,
                // before waiting for FormSubmit's slow reply: if the process is killed during that
                // wait (seen on 1.35: the same old 1.33 crash arrived three times), the next launch
                // must not send it again.
                runCatching { marker.writeText(stamp) }
                    .onFailure { Log.w(TAG, "crash marker write failed: ${it.message}") }
            })
        ) {
            // The server refused after the body was written (or the request failed before it was):
            // drop the provisional marker so a real rejection stays retryable on the next launch.
            runCatching { if (marker.isFile && marker.readText() == stamp) marker.delete() }
            return
        }
        runCatching { marker.writeText(stamp) }
            .onFailure { Log.w(TAG, "crash marker write failed: ${it.message}") }
        Log.i(TAG, "crash report uploaded")
    }

    /**
     * Mail the playback report the user chose to send. Shares the crash reporter's endpoint, size
     * limit and JSON shape; unlike a crash there is no marker — each press is a deliberate send.
     * Blocking IO wrapped in Dispatchers.IO, so the More screen can `await` the answer and show it.
     */
    suspend fun sendPlaybackLog(context: Context, report: String): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        runCatching { post(app, subject(app, "playback log"), report) }
            .onFailure { Log.w(TAG, "playback log upload failed: ${it.message}") }
            .getOrDefault(false)
    }

    /** POST one report as mail. Blocking; both callers already run off the main thread. */
    private fun post(
        app: Context,
        subject: String,
        report: String,
        onBodyWritten: (() -> Unit)? = null,
    ): Boolean {
        val body = MailReportCodec.encodeForMail(report)
        val json = JSONObject()
            // Name, version and report kind in the subject: the version separates releases, and the
            // crash signature threads repeated reports in a mail client's conversation view.
            .put("_subject", subject)
            .put("_captcha", "false")
            .put("_template", "table")
            .put("report", body)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)

        var connection: HttpURLConnection? = null
        var bodyWritten = false
        try {
            connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(bytes.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Origin", "https://github.com")
                setRequestProperty("Referer", "https://github.com/dimzon/moe-tv-site")
                setRequestProperty("User-Agent", "MOETV/" + CoreBuildInfo.versionName)
            }
            connection.outputStream.use { it.write(bytes) }
            // The whole POST is out: FormSubmit delivers the mail once it has the body, so a lost or
            // unreadable reply must not make the crash uploader mail the same report on every launch
            // (5ba37aa5 arrived twice from 1.34 after such a lost reply).
            bodyWritten = true
            onBodyWritten?.invoke()
            val code = connection.responseCode
            val input = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = input?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == HttpURLConnection.HTTP_OK && JSONObject(response).optString("success") == "true") return true
            Log.w(TAG, "upload rejected: $code $response")
            return false
        } catch (t: Throwable) {
            if (bodyWritten) {
                Log.w(TAG, "upload reply lost after request was sent — treating as delivered: ${t.message}")
                return true
            }
            Log.w(TAG, "upload failed: ${t.message}")
            return false
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * "МОЁ ТВ 1.9 (114) crash 1a2b3c4d" — the app's launcher label, the version it was built with,
     * and what the report is. Mail clients thread identical subjects, so every report of the same
     * crash on the same release lands in one conversation.
     */
    private fun subject(app: Context, kind: String): String {
        val name = runCatching { app.packageManager.getApplicationLabel(app.applicationInfo).toString() }
            .getOrDefault("МОЁ ТВ")
        return "$name ${CoreBuildInfo.versionName} (${CoreBuildInfo.versionCode}) $kind"
    }

    /** rot13: shifts letters by 13 and back; digits and separators pass through. */
    private fun rot13(value: String): String {
        val out = StringBuilder(value.length)
        for (c in value) {
            when {
                c in 'a'..'z' -> out.append('a' + (c - 'a' + 13) % 26)
                c in 'A'..'Z' -> out.append('A' + (c - 'A' + 13) % 26)
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}
