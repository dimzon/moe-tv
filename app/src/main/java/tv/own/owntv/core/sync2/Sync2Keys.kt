package tv.own.owntv.core.sync2

import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Key material of the rewritten sync: one pairing secret per peer, two derived subkeys.
 *
 * The secret itself never travels (it is neither a header nor a container password verbatim):
 * request signing uses the "auth" subkey, container sealing the "enc" subkey, both HKDF-SHA256
 * outputs over the secret. One leaked usage (say, a signed transcript) says nothing about the
 * other subkey, and rotating the derivation is a protocol bump, not a re-pairing.
 */
object Sync2Keys {

    /** 256 bits from [SecureRandom], hex — the same minting the legacy pairing used. */
    fun newSecret(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.let(::hex)

    /** The (auth, enc) subkeys of [secretHex], each 32 bytes hex. */
    fun derive(secretHex: String): Pair<String, String> {
        val ikm = unhex(secretHex)
        val auth = hkdf(ikm, INFO_AUTH)
        val enc = hkdf(ikm, INFO_ENC)
        return hex(auth) to hex(enc)
    }

    fun authKey(secretHex: String): String = derive(secretHex).first

    fun encKey(secretHex: String): String = derive(secretHex).second

    /** A fresh six-digit pairing PIN for the ceremony; rate limiting lives on the server side. */
    fun newPin(): String = "%06d".format(Locale.ROOT, SecureRandom().nextInt(1_000_000))

    private fun hkdf(ikm: ByteArray, info: String): ByteArray {
        // RFC 5869, salt = zeros (the IKM is already high-entropy), L = 32 (one expand block).
        val prk = hmac(ByteArray(32), ikm)
        return hmac(prk, info.toByteArray(Charsets.UTF_8) + byteArrayOf(1))
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }

    fun unhex(text: String): ByteArray {
        val clean = text.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        return ByteArray(clean.length / 2) { i ->
            ((clean[i * 2].digitToInt(16) shl 4) or clean[i * 2 + 1].digitToInt(16)).toByte()
        }
    }

    private const val INFO_AUTH = "owntv-sync2/auth"
    private const val INFO_ENC = "owntv-sync2/enc"
}
