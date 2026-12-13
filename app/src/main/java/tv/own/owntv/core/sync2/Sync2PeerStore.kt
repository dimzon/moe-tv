package tv.own.owntv.core.sync2

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.sync2Store: DataStore<Preferences> by preferencesDataStore(name = "owntv_sync2_peers")
private val SELF_ID_KEY = stringPreferencesKey("selfId")
private val PEERS_KEY = stringPreferencesKey("peers")
private val GAP_MS_KEY = intPreferencesKey("gapMs")

/**
 * One paired television, as this device remembers it.
 *
 * [give] is what this device hands to the peer, [read] what it pulls from the peer — ticks are
 * per-peer and per-kind, deliberately independent (filed under the legacy global matrix's
 * replacement). [refusedPull] is learned from the peer's explicit `section-not-granted` answers,
 * so the UI can say "TV2 does not give favorites" instead of the user wondering. [appliedHashes]
 * remembers the payload checksum last successfully applied from this peer per kind, so an unchanged
 * section is recognised and never merged into the database a second time. [broken] marks a peer
 * whose stored secret no longer verifies — kept in the
 * list with a badge rather than silently dropped, re-pairing replaces the row.
 */
data class Sync2Peer(
    val id: String,
    val name: String,
    val address: String,
    val port: Int = Sync2Protocol.PORT,
    /** Stored secret form: `enc:<iv>:<ct>` (Keystore-wrapped) or `plain:<secret>` fallback. */
    val secretStored: String,
    val give: Set<String>,
    val read: Set<String>,
    val refusedPull: Set<String> = emptySet(),
    /** kind → SHA-256 of the last payload from this peer that was fully applied here. */
    val appliedHashes: Map<String, String> = emptyMap(),
    val broken: Boolean = false,
    val pairedAt: Long = 0,
    val lastSuccessAt: Long = 0,
    val lastAttemptAt: Long = 0,
    val failures: Int = 0,
    /** How often this device pulls from the peer (ms); -1 = the store-wide default gap. */
    val pullGapMs: Long = -1,
)

/**
 * Paired devices and this installation's identity for the rewritten sync.
 *
 * A clean break by design: its own DataStore, its own selfId, nothing read from the legacy
 * pairing store. Secrets are wrapped with an AndroidKeyStore AES-GCM key — a dumped DataStore
 * file alone no longer hands out every pairing secret. Where the Keystore is unavailable the
 * secret falls back to plaintext storage (marked, and logged) rather than failing pairing.
 */
class Sync2PeerStore private constructor(private val store: DataStore<Preferences>) {

    constructor(context: Context) : this(context.applicationContext.sync2Store)

    /** Test seam: an isolated store file simulating the other television in one process. */
    internal constructor(context: Context, dataStore: DataStore<Preferences>) : this(dataStore)

    val peers: Flow<List<Sync2Peer>> = store.data.map { prefs -> parse(prefs[PEERS_KEY]) }

    suspend fun current(): List<Sync2Peer> = parse(store.data.first()[PEERS_KEY])

    suspend fun peer(id: String): Sync2Peer? = current().firstOrNull { it.id == id }

    /** This installation's sync identity, minted once. Independent of the legacy pairing store. */
    suspend fun selfId(): String {
        val prefs = store.data.first()
        prefs[SELF_ID_KEY]?.takeIf { it.isNotBlank() }?.let { existing ->
            // A self-peer row can only come from pairing with ourselves before the self-pairing
            // refusal existed (scan used to offer ourselves as a stranger). Drop it on sight.
            if (parse(prefs[PEERS_KEY]).any { it.id == existing }) {
                Log.w(TAG, "dropping self-pairing record")
                remove(existing)
            }
            return existing
        }
        var minted = UUID.randomUUID().toString()
        store.edit { prefs ->
            val existing = prefs[SELF_ID_KEY]?.takeIf { it.isNotBlank() }
            if (existing == null) prefs[SELF_ID_KEY] = minted else minted = existing
        }
        return minted
    }

    /** Minimum gap between successful passes with a peer; ticks cannot make it more eager. */
    val gapMs: Flow<Long> = store.data.map { (it[GAP_MS_KEY]?.toLong() ?: DEFAULT_GAP_MS) }

    suspend fun setGapMs(ms: Long) {
        store.edit { it[GAP_MS_KEY] = ms.coerceIn(0L, 7 * 24 * 3600_000L).toInt() }
    }

    /** Insert or replace the row for [peer] (re-pairing the same television updates, never duplicates). */
    suspend fun put(peer: Sync2Peer) {
        store.edit { prefs ->
            val list = parse(prefs[PEERS_KEY]).filterNot { it.id == peer.id } + peer
            prefs[PEERS_KEY] = serialize(list)
        }
    }

    suspend fun remove(id: String) {
        store.edit { prefs ->
            prefs[PEERS_KEY] = serialize(parse(prefs[PEERS_KEY]).filterNot { it.id == id })
        }
    }

    suspend fun updateAddress(id: String, address: String, port: Int = Sync2Protocol.PORT) {
        mutate(id) { it.copy(address = address, port = port) }
    }

    suspend fun setPullGap(id: String, gapMs: Long) {
        mutate(id) { it.copy(pullGapMs = gapMs) }
    }

    suspend fun setTicks(id: String, give: Set<String>, read: Set<String>) {
        mutate(id) { it.copy(give = give, read = read, refusedPull = it.refusedPull intersect give) }
    }

    suspend fun recordOutcome(
        id: String,
        nowMs: Long,
        success: Boolean,
        refusedPull: Set<String> = emptySet(),
        broken: Boolean = false,
    ) {
        mutate(id) { p ->
            p.copy(
                lastAttemptAt = nowMs,
                lastSuccessAt = if (success) nowMs else p.lastSuccessAt,
                failures = if (success) 0 else p.failures + 1,
                refusedPull = p.refusedPull + refusedPull,
                broken = broken || p.broken,
            )
        }
    }

    /** Remembers [hash] as the last payload of [kind] fully applied from [id] — the unchanged check for the next pass. */
    suspend fun recordAppliedHash(id: String, kind: String, hash: String) {
        if (hash.isBlank()) return
        mutate(id) { it.copy(appliedHashes = it.appliedHashes + (kind to hash)) }
    }

    /**
     * Drops every remembered applied hash. Called after a whole-database RESTORE: the rows the
     * hashes vouch for were just replaced by an older snapshot, so "already applied" is a lie
     * until each peer's section is pulled and applied once more.
     */
    suspend fun clearAppliedHashes() {
        store.edit { prefs ->
            val list = parse(prefs[PEERS_KEY])
            if (list.any { it.appliedHashes.isNotEmpty() }) {
                prefs[PEERS_KEY] = serialize(list.map { it.copy(appliedHashes = emptyMap()) })
            }
        }
    }

    /** The pairing secret of [peer], unwrapped. Null when it cannot be recovered (key lost). */
    fun secretOf(peer: Sync2Peer): String? = unwrap(peer.secretStored)

    fun wrapSecret(secret: String): String = wrap(secret)

    private suspend fun mutate(id: String, transform: (Sync2Peer) -> Sync2Peer) {
        store.edit { prefs ->
            val list = parse(prefs[PEERS_KEY])
            if (list.none { it.id == id }) return@edit
            prefs[PEERS_KEY] = serialize(list.map { if (it.id == id) transform(it) else it })
        }
    }

    private fun parse(raw: String?): List<Sync2Peer> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                add(
                    Sync2Peer(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        address = o.optString("address"),
                        port = o.optInt("port", Sync2Protocol.PORT),
                        secretStored = o.optString("secret"),
                        give = o.optJSONArray("give").kinds(),
                        read = o.optJSONArray("read").kinds(),
                        refusedPull = o.optJSONArray("refusedPull").kinds(),
                        appliedHashes = o.optJSONObject("appliedHashes")?.hashes().orEmpty(),
                        broken = o.optBoolean("broken"),
                        pairedAt = o.optLong("pairedAt"),
                        lastSuccessAt = o.optLong("lastSuccessAt"),
                        lastAttemptAt = o.optLong("lastAttemptAt"),
                        failures = o.optInt("failures"),
                        pullGapMs = o.optLong("pullGapMs", -1),
                    ),
                )
            }
        }.filter { it.id.isNotBlank() && it.secretStored.isNotBlank() }
    }

    private fun JSONObject.hashes(): Map<String, String> = buildMap {
        for (kind in Sync2Protocol.KINDS) {
            val value = optString(kind)
            if (value.isNotBlank()) put(kind, value)
        }
    }

    private fun JSONArray?.kinds(): Set<String> {
        if (this == null) return emptySet()
        return buildSet {
            for (i in 0 until length()) {
                val k = optString(i)
                if (k in Sync2Protocol.KINDS) add(k)
            }
        }
    }

    private fun serialize(peers: List<Sync2Peer>): String {
        val array = JSONArray()
        peers.forEach { p ->
            array.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("address", p.address)
                    .put("port", p.port)
                    .put("secret", p.secretStored)
                    .put("give", JSONArray(p.give.toList()))
                    .put("read", JSONArray(p.read.toList()))
                    .put("refusedPull", JSONArray(p.refusedPull.toList()))
                    .put("appliedHashes", JSONObject(p.appliedHashes))
                    .put("broken", p.broken)
                    .put("pairedAt", p.pairedAt)
                    .put("lastSuccessAt", p.lastSuccessAt)
                    .put("lastAttemptAt", p.lastAttemptAt)
                    .put("failures", p.failures)
                    .put("pullGapMs", p.pullGapMs),
            )
        }
        return array.toString()
    }

    // --- Secret wrapping (AndroidKeyStore AES-GCM, plaintext only as a logged fallback) ---

    private fun wrap(secret: String): String {
        val cipherKey = keystoreKey() ?: run {
            Log.w(TAG, "Keystore unavailable — pairing secret stored without wrapping")
            return PLAIN_PREFIX + secret
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, cipherKey)
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ct = Base64.encodeToString(cipher.doFinal(secret.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        return ENC_PREFIX + iv + ":" + ct
    }

    private fun unwrap(stored: String): String? = when {
        stored.startsWith(PLAIN_PREFIX) -> stored.removePrefix(PLAIN_PREFIX)
        stored.startsWith(ENC_PREFIX) -> runCatching {
            val parts = stored.removePrefix(ENC_PREFIX).split(":", limit = 2)
            if (parts.size != 2) return null
            val key = keystoreKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, key,
                GCMParameterSpec(TAG_BITS, Base64.decode(parts[0], Base64.NO_WRAP)),
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull()
        else -> null
    }

    private fun keystoreKey(): SecretKey? = runCatching {
        // Reuse the alias' key when it exists: generating again would REPLACE it and every
        // previously wrapped secret would become undecryptable (measured: first signed request
        // after pairing answered 401 unpaired).
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@runCatching it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generator.generateKey()
    }.getOrElse {
        Log.w(TAG, "sync2 wrapping key unavailable", it)
        null
    }

    companion object {
        const val TAG = "Sync2Store"
        const val KEY_ALIAS = "owntv-sync2-wrap"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val ENC_PREFIX = "enc:"
        const val PLAIN_PREFIX = "plain:"
        // Due on every lifecycle trigger (foreground/background/network): with the unchanged-hash
        // skip an idle pass costs a signed whoami plus one hash compare, not a database merge.
        const val DEFAULT_GAP_MS = 0L
    }
}
