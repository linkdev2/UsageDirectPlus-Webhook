package godau.fynn.usagedirectplus.webhook

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM helper for signing webhook request bodies with HMAC-SHA256.
 *
 * The signed message binds the Unix timestamp (seconds) to the exact raw UTF-8 body bytes:
 * `"<timestampSeconds>.<rawBody>"`. Receivers can verify the signature in constant time and
 * reject replayed requests outside their accepted timestamp window.
 */
object HmacSigner {
    private const val ALGORITHM = "HmacSHA256"
    const val SIGNATURE_PREFIX = "sha256="
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /**
     * Computes `sha256=<lowercase-hex>` for the given [secret], [timestampSeconds], and [rawBody].
     */
    fun sign(secret: String, timestampSeconds: Long, rawBody: ByteArray): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), ALGORITHM))
        mac.update("$timestampSeconds.".toByteArray(Charsets.UTF_8))
        val digest = mac.doFinal(rawBody)
        return SIGNATURE_PREFIX + digest.toLowerHex()
    }

    private fun ByteArray.toLowerHex(): String {
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
