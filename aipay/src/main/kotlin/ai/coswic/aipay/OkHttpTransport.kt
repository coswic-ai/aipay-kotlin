package ai.coswic.aipay

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The default transport, on OkHttp. Cancelling the coroutine cancels the HTTP call. Redirects are never
 * followed (the access token and the Replay-Key go only where they were sent).
 *
 * @param client pass your app's OkHttpClient to share its connection pool. Keep a read timeout of several
 *   minutes: a non-streaming answer can take that long.
 */
class OkHttpTransport(client: OkHttpClient = defaultClient) : AIPayHttpTransport {
  private val client: OkHttpClient =
    if (client.followRedirects || client.followSslRedirects) {
      client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    } else {
      client
    }

  override suspend fun send(request: AIPayHttpRequest): AIPayHttpResponse {
    // Already cancelled: send nothing.
    currentCoroutineContext().ensureActive()
    val builder = Request.Builder().url(request.url)
    for ((name, value) in request.headers) builder.header(name, value)
    // No media type on the body: the Content-Type header is sent exactly as given.
    // OkHttp may repeat replayable POSTs on 408/503 or a lost connection. The SDK owns
    // retry decisions (including the decision to leave an unknown outcome with the caller).
    val bytes = request.body ?: if (request.method == "POST") ByteArray(0) else null
    val body = bytes?.let {
      object : RequestBody() {
        override fun contentType() = null
        override fun contentLength(): Long = it.size.toLong()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) {
          // Limit the extra buffered copy of a large inline recording on smaller heaps.
          var offset = 0
          while (offset < it.size) {
            val count = minOf(8192, it.size - offset)
            sink.write(it, offset, count)
            offset += count
          }
        }
      }
    }
    builder.method(request.method, body)
    val call = client.newCall(builder.build())
    val response =
      suspendCancellableCoroutine<Response> { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
          object : Callback {
            override fun onResponse(call: Call, response: Response) {
              // Cancelled before the caller took it: release it without blocking the thread that runs this.
              continuation.resume(response) { _, value, _ -> release(call, value, finished = false) }
            }

            override fun onFailure(call: Call, e: IOException) {
              continuation.resumeWithException(if (call.isCanceled()) CallCancelledException(e) else e)
            }
          },
        )
      }
    return OkHttpResponse(call, response)
  }

  companion object {
    /** 330 seconds between bytes: outlasts the server's own five-minute limits. */
    private val defaultClient: OkHttpClient by lazy {
      OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(330, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    }

    /** One transport (one connection pool) for the whole app. */
    val shared: OkHttpTransport by lazy { OkHttpTransport() }
  }
}

private val ioExecutor: Executor = Dispatchers.IO.asExecutor()

/**
 * Releases [response] without network I/O on the calling thread, which may be Android's main thread (there it
 * throws NetworkOnMainThreadException). Closing a body that has not reached its end does I/O: an HTTP/2 stream
 * reset is written, an HTTP/1.1 body is read on for up to 100 ms. So the call is cancelled first (that only
 * closes the socket or schedules the reset, and ends a read in progress), then the response is closed on an IO
 * thread under [lock], after any read in progress.
 */
private fun release(call: Call, response: Response, finished: Boolean, lock: Any = Any()) {
  if (!finished) call.cancel()
  ioExecutor.execute {
    synchronized(lock) {
      try {
        response.close()
      } catch (e: Exception) {
        // Nothing more to release.
      }
    }
  }
}

private class OkHttpResponse(private val call: Call, private val response: Response) : AIPayHttpResponse {
  override val status: Int = response.code
  private val input: InputStream by lazy { response.body.byteStream() }

  /** Reads and the close run on IO threads one at a time: the body's source is not thread-safe. */
  private val lock = Any()
  private val closed = AtomicBoolean(false)

  /** The body was read to its end: closing it then needs no I/O, and the connection can be reused. */
  @Volatile private var finished = false

  override fun header(name: String): String? = response.header(name)

  override suspend fun read(): ByteArray? {
    // A blocking read on an IO thread; cancelling the coroutine cancels the call, which ends the read.
    val buffer = ByteArray(16 * 1024)
    val count =
      suspendCancellableCoroutine<Int> { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        ioExecutor.execute {
          try {
            val count =
              synchronized(lock) {
                if (closed.get()) throw IOException("the response was closed")
                input.read(buffer)
              }
            if (count < 0) finished = true
            continuation.resume(count)
          } catch (e: IOException) {
            continuation.resumeWithException(if (call.isCanceled()) CallCancelledException(e) else e)
          } catch (e: Throwable) {
            continuation.resumeWithException(e)
          }
        }
      }
    return if (count < 0) null else buffer.copyOf(count)
  }

  /** Returns at once and is safe from any thread, the main thread included (see [release]). */
  override fun close() {
    if (closed.compareAndSet(false, true)) release(call, response, finished, lock)
  }
}
