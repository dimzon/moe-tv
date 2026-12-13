package tv.own.owntv.core.sync2

import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import tv.own.owntv.core.sync.local.LocalAutoSyncAuth

/** The far device refused, with [code] and the reason it gave (see [Sync2Protocol] reasons). */
class Sync2HttpException(val code: Int, val reason: String?) : Exception("HTTP $code $reason")

/** The far device said this section is not granted (403 `section-not-granted`) — by design, not a failure. */
class Sync2SectionRefused(val kind: String) : Exception("section-not-granted: $kind")

/** The section is unchanged since the checksum we presented (304) — nothing arrived, nothing to apply. */
class Sync2Unchanged : Exception("unchanged")

/**
 * The caller's side of the rewritten sync: unsigned identification hello, PIN pairing, then
 * signed requests with the pairing secret's derived auth key. The secret itself never travels.
 */
class Sync2Client(private val clock: () -> Long = System::currentTimeMillis) {

    /** Who answered at that address; [protocol] is its handshake version (0 when garbled/absent). */
    data class Hello(val deviceId: String, val name: String, val protocol: Int)

    suspend fun hello(address: String, port: Int): Hello = withContext(Dispatchers.IO) {
        val json = JSONObject(unsigned("GET", address, port, Sync2Protocol.PATH_HELLO, ByteArray(0), HELLO_TIMEOUT_MS, null).toString(Charsets.UTF_8))
        Hello(json.optString("device"), json.optString("name"), json.optInt("protocol"))
    }

    /** Trades the PIN for the pairing secret; [myName]/[myId] tell the host who is asking. */
    suspend fun pair(address: String, port: Int, pin: String, myName: String, myId: String): String =
        withContext(Dispatchers.IO) {
            val body = "name=${java.net.URLEncoder.encode(myName, "UTF-8")}&id=${java.net.URLEncoder.encode(myId, "UTF-8")}"
            val json = JSONObject(
                unsigned("POST", address, port, Sync2Protocol.PATH_PAIR, body.toByteArray(Charsets.UTF_8), HELLO_TIMEOUT_MS, pin)
                    .toString(Charsets.UTF_8),
            )
            json.optString("secret").also { if (it.isBlank()) throw Sync2HttpException(200, "no-secret") }
        }

    /** Signed proof of possession: asks who the far side is, signed with our pairing secret. */
    suspend fun whoami(address: String, port: Int, selfId: String, secret: String): String =
        withContext(Dispatchers.IO) {
            val json = JSONObject(signed("GET", address, port, Sync2Protocol.PATH_WHOAMI, selfId, secret, ByteArray(0), HELLO_TIMEOUT_MS).toString(Charsets.UTF_8))
            json.optString("device")
        }

    /**
     * Pulls one section's sealed container into [into]. [ifHash] is the checksum of the payload
     * last applied from this peer: the far side answers 304 ([Sync2Unchanged]) when nothing
     * changed. Throws [Sync2SectionRefused] on a 403 grant refusal.
     */
    suspend fun exportKind(address: String, port: Int, selfId: String, secret: String, kind: String, into: File, ifHash: String? = null): File =
        withContext(Dispatchers.IO) {
            val bytes = try {
                signedCatchingRefusal(kind) {
                    signed("GET", address, port, Sync2Protocol.exportPath(kind), selfId, secret, ByteArray(0), TRANSFER_TIMEOUT_MS, ifHash)
                }
            } catch (e: Sync2HttpException) {
                if (e.code == 304) throw Sync2Unchanged()
                throw e
            }
            if (bytes.isEmpty()) throw Sync2HttpException(204, null)
            into.parentFile?.mkdirs()
            into.writeBytes(bytes)
            into
        }

    /** Tells the peer this pairing is dissolved here, so it dissolves its side too. */
    suspend fun unpair(address: String, port: Int, selfId: String, secret: String) = withContext(Dispatchers.IO) {
        signed("POST", address, port, Sync2Protocol.PATH_UNPAIR, selfId, secret, ByteArray(0), HELLO_TIMEOUT_MS)
        Unit
    }

    private inline fun signedCatchingRefusal(kind: String, block: () -> ByteArray): ByteArray = try {
        block()
    } catch (e: Sync2HttpException) {
        if (e.code == 403 && e.reason == Sync2Protocol.REASON_SECTION_NOT_GRANTED) throw Sync2SectionRefused(kind)
        throw e
    }

    private fun signed(
        method: String,
        address: String,
        port: Int,
        path: String,
        selfId: String,
        secret: String,
        body: ByteArray,
        readTimeoutMs: Int,
        hash: String? = null,
    ): ByteArray {
        val authKey = Sync2Keys.authKey(secret)
        val time = clock()
        val nonce = LocalAutoSyncAuth.newNonce()
        return unsigned(method, address, port, path, body, readTimeoutMs, null) { conn ->
            if (!hash.isNullOrBlank()) conn.setRequestProperty(Sync2Protocol.HEADER_HASH, hash)
            conn.setRequestProperty(LocalAutoSyncAuth.HEADER_DEVICE, selfId)
            conn.setRequestProperty(LocalAutoSyncAuth.HEADER_TIME, time.toString())
            conn.setRequestProperty(LocalAutoSyncAuth.HEADER_NONCE, nonce)
            conn.setRequestProperty(
                LocalAutoSyncAuth.HEADER_SIGNATURE,
                LocalAutoSyncAuth.sign(authKey, method, path, time, nonce, body),
            )
        }
    }

    private fun unsigned(
        method: String,
        address: String,
        port: Int,
        path: String,
        body: ByteArray,
        readTimeoutMs: Int,
        pin: String?,
        configure: (HttpURLConnection) -> Unit = {},
    ): ByteArray {
        val host = address.removePrefix("http://").substringBefore('/').substringBefore(':')
        val connection = (URL("http://$host:$port$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            instanceFollowRedirects = false
            requestMethod = method
            if (pin != null) setRequestProperty(Sync2Protocol.HEADER_PIN, pin)
            configure(this)
        }
        try {
            if (method == "POST") {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                val reason = runCatching {
                    JSONObject(connection.errorStream.use { it.readBytes() }.toString(Charsets.UTF_8)).optString("reason")
                }.getOrNull()
                Log.w(TAG, "sync2 $path refused: HTTP $code $reason")
                throw Sync2HttpException(code, reason)
            }
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TAG = "Sync2Client"
        const val CONNECT_TIMEOUT_MS = 4_000
        const val HELLO_TIMEOUT_MS = 5_000
        const val TRANSFER_TIMEOUT_MS = 120_000
    }
}
