package ai.coswic.aipay

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException

/** One HTTP request as the SDK sends it. */
class AIPayHttpRequest(
  val method: String,
  val url: String,
  val headers: Map<String, String> = emptyMap(),
  val body: ByteArray? = null,
) {
  /** A header by case-insensitive name, or null. */
  fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

  // Never print headers: they carry the access token and the Replay-Key.
  override fun toString(): String = "AIPayHttpRequest($method $url)"
}

/** An HTTP response whose status and headers have arrived; the body is read in parts. */
interface AIPayHttpResponse : Closeable {
  val status: Int

  /** A response header by case-insensitive name, or null. */
  fun header(name: String): String?

  /** The next part of the body, or null at its end. Throws when the body cannot be read. */
  suspend fun read(): ByteArray?

  /**
   * Releases the connection, also when the body was not read to the end. It is called from any thread, Android's
   * main thread included: it must return at once and do no network I/O on the calling thread.
   */
  override fun close()
}

/**
 * Sends HTTP requests. [OkHttpTransport] is the default; tests pass their own.
 *
 * [send] returns once the status and headers have arrived and throws when no response arrived at all. The
 * SDK relies on that split: a failure before the response may be retried with the same keys, a failure
 * while reading the body is never retried automatically (the request has probably run).
 */
interface AIPayHttpTransport {
  suspend fun send(request: AIPayHttpRequest): AIPayHttpResponse
}

/** The HTTP call was cancelled through OkHttp (`Call.cancel()`), not by coroutine cancellation. */
class CallCancelledException(cause: IOException) : IOException("the HTTP call was cancelled", cause)

/** Body read limit for ordinary (non-streaming) responses. */
internal const val MAX_RESPONSE_BODY_BYTES = 64 * 1024 * 1024

internal class ResponseBodyTooLarge(limit: Int) : IOException("response body exceeded $limit bytes")

/** Reads the whole body (bounded). */
internal suspend fun AIPayHttpResponse.collectBody(limit: Int = MAX_RESPONSE_BODY_BYTES): ByteArray {
  val out = ByteArrayOutputStream()
  while (true) {
    val chunk = read() ?: break
    if (out.size().toLong() + chunk.size > limit) throw ResponseBodyTooLarge(limit)
    out.write(chunk)
  }
  return out.toByteArray()
}
