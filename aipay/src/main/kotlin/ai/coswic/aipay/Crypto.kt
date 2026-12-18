package ai.coswic.aipay

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/** Randomness and hashing for PKCE, state and request keys (the system CSPRNG; no dependency). */
internal object AIPayCrypto {
  private val random = SecureRandom()
  private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

  fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

  fun randomBase64Url(count: Int): String = base64Url(randomBytes(count))

  /** A random (version 4) UUID, lowercase. */
  fun randomUuid(): String = UUID.randomUUID().toString()

  /** The PKCE S256 challenge of a verifier: base64url(SHA-256(ASCII verifier)), RFC 7636 §4.2. */
  fun codeChallenge(verifier: String): String =
    base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

  /** Base64url without padding (RFC 4648 §5). java.util.Base64 is missing before Android 8. */
  fun base64Url(bytes: ByteArray): String {
    val out = StringBuilder((bytes.size * 4 + 2) / 3)
    var i = 0
    while (i + 3 <= bytes.size) {
      val n = (bytes[i].toInt() and 0xff shl 16) or (bytes[i + 1].toInt() and 0xff shl 8) or (bytes[i + 2].toInt() and 0xff)
      out.append(ALPHABET[n ushr 18 and 63]).append(ALPHABET[n ushr 12 and 63])
        .append(ALPHABET[n ushr 6 and 63]).append(ALPHABET[n and 63])
      i += 3
    }
    when (bytes.size - i) {
      1 -> {
        val n = bytes[i].toInt() and 0xff shl 16
        out.append(ALPHABET[n ushr 18 and 63]).append(ALPHABET[n ushr 12 and 63])
      }
      2 -> {
        val n = (bytes[i].toInt() and 0xff shl 16) or (bytes[i + 1].toInt() and 0xff shl 8)
        out.append(ALPHABET[n ushr 18 and 63]).append(ALPHABET[n ushr 12 and 63]).append(ALPHABET[n ushr 6 and 63])
      }
    }
    return out.toString()
  }
}

/**
 * A fresh Replay-Key: 32 random bytes from the system CSPRNG, base64url (43 characters). Keep it with
 * the Idempotency-Key it was sent with.
 */
fun generateReplayKey(): String = AIPayCrypto.randomBase64Url(32)
