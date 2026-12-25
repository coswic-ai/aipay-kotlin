package ai.coswic.aipay

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import javax.net.SocketFactory
import kotlin.concurrent.thread
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The OkHttp transport against a real local HTTP server (the JDK's). */
class OkHttpTransportTest {
  private class Recorded(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

  private lateinit var server: HttpServer
  private lateinit var executor: ExecutorService
  private val received = LinkedBlockingQueue<Recorded>()
  private val release = CountDownLatch(1)
  private val firstPartRead = CountDownLatch(1)
  private val transport = OkHttpTransport()

  @Before
  fun start() {
    executor = Executors.newCachedThreadPool()
    server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.executor = executor
    server.createContext("/") { exchange ->
      try {
        handle(exchange)
      } finally {
        exchange.close()
      }
    }
    server.start()
  }

  @After
  fun stop() {
    release.countDown()
    firstPartRead.countDown()
    server.stop(0)
    executor.shutdownNow()
  }

  private val base: String get() = "http://127.0.0.1:${server.address.port}"

  private fun handle(exchange: HttpExchange) {
    val body = exchange.requestBody.readBytes()
    val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }
    received.add(Recorded(exchange.requestMethod, exchange.requestURI.path, headers, body))
    when (exchange.requestURI.path) {
      "/echo" -> {
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.responseHeaders.add("X-Test", "yes")
        exchange.sendResponseHeaders(201, body.size.toLong())
        exchange.responseBody.write(body)
      }
      "/error" -> {
        val text = "oops".toByteArray()
        exchange.sendResponseHeaders(500, text.size.toLong())
        exchange.responseBody.write(text)
      }
      "/v1/audio/transcriptions" -> exchange.sendResponseHeaders(408, -1)
      "/redirect" -> {
        exchange.responseHeaders.add("Location", "$base/echo")
        exchange.sendResponseHeaders(307, -1)
      }
      "/wait" -> {
        release.await(20, TimeUnit.SECONDS)
        exchange.sendResponseHeaders(204, -1)
      }
      "/stream" -> {
        // Chunked, without a length: the second part only after the client has read the first.
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.write("data: 1\n\n".toByteArray())
        exchange.responseBody.flush()
        firstPartRead.await(20, TimeUnit.SECONDS)
        exchange.responseBody.write("data: 2\n\n".toByteArray())
        exchange.responseBody.flush()
      }
      "/stall" -> {
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.write("data: 1\n\n".toByteArray())
        exchange.responseBody.flush()
        release.await(20, TimeUnit.SECONDS)
      }
      "/stalled/v1/chat/completions" -> {
        // One delta, then nothing until the test ends.
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.write(sseBody(chunkFrame("""{"role":"assistant","content":"Hi"}""")).toByteArray())
        exchange.responseBody.flush()
        release.await(20, TimeUnit.SECONDS)
      }
      "/v1/chat/completions" -> {
        val text = sseBody(chunkFrame("""{"role":"assistant","content":"Hi"}"""), receiptFrame(), "[DONE]").toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.sendResponseHeaders(200, 0)
        for (index in text.indices step 7) {
          exchange.responseBody.write(text, index, minOf(7, text.size - index))
          exchange.responseBody.flush()
        }
      }
      else -> exchange.sendResponseHeaders(404, -1)
    }
  }

  @Test
  fun sendsTheRequestAsGivenAndReadsTheResponse() = blocking {
    val body = """{"a":1}""".toByteArray()
    val response =
      transport.send(
        AIPayHttpRequest(
          "POST", "$base/echo",
          mapOf("Authorization" to "Bearer token-1", "Content-Type" to "application/json", "Idempotency-Key" to "key-1"),
          body,
        ),
      )
    assertEquals(201, response.status)
    assertEquals("application/json", response.header("content-type"))
    assertEquals("yes", response.header("x-TEST"))
    assertNull(response.header("x-missing"))
    assertTrue(body.contentEquals(response.collectBody()))
    response.close()

    val recorded = received.take()
    assertEquals("POST", recorded.method)
    assertEquals("application/json", recorded.headers["content-type"], "the Content-Type is sent exactly as given")
    assertEquals("Bearer token-1", recorded.headers["authorization"])
    assertEquals("key-1", recorded.headers["idempotency-key"])
    assertTrue(body.contentEquals(recorded.body))
  }

  @Test
  fun paidPostIsNotRepeatedOnTimeout() = blocking {
    val response = transport.send(
      AIPayHttpRequest("POST", "$base/v1/audio/transcriptions", mapOf("Idempotency-Key" to "id"), "{}".toByteArray()),
    )
    assertEquals(408, response.status)
    response.close()
    assertEquals(listOf("/v1/audio/transcriptions"), received.map { it.path })
  }

  @Test
  fun errorStatusesAreResponsesAndRedirectsAreNotFollowed() = blocking {
    val error = transport.send(AIPayHttpRequest("GET", "$base/error"))
    assertEquals(500, error.status)
    assertEquals("oops", error.collectBody().decodeToString())
    error.close()

    val redirect = transport.send(AIPayHttpRequest("POST", "$base/redirect", mapOf("Replay-Key" to "secret"), "{}".toByteArray()))
    assertEquals(307, redirect.status)
    redirect.close()
    // Only the two requests above: the Replay-Key never followed the redirect.
    delay(100)
    assertEquals(listOf("/error", "/redirect"), received.map { it.path })
  }

  @Test
  fun cancellingWhileWaitingForTheResponseCancelsTheCall() = blocking {
    val call = async { transport.send(AIPayHttpRequest("GET", "$base/wait")) }
    while (received.isEmpty()) delay(5)
    val started = System.nanoTime()
    call.cancel()
    assertIs<CancellationException>(thrown { call.await() })
    assertTrue(System.nanoTime() - started < 5_000_000_000L, "cancellation does not wait for the server")
  }

  @Test
  fun anAlreadyCancelledCallerSendsNothing() = blocking {
    val call =
      async {
        currentCoroutineContext().job.cancel()
        transport.send(AIPayHttpRequest("POST", "$base/echo", body = "x".toByteArray()))
      }
    assertIs<CancellationException>(thrown { call.await() })
    delay(200)
    assertTrue(received.isEmpty())
  }

  @Test
  fun noServerIsAConnectionFailure() = blocking {
    val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    val error = thrown { transport.send(AIPayHttpRequest("GET", "http://127.0.0.1:$port/x")) }
    assertIs<IOException>(error)
    assertFalse(error is CallCancelledException)
  }

  @Test
  fun theBodyArrivesInPartsWithoutALength() = blocking {
    val response = transport.send(AIPayHttpRequest("GET", "$base/stream"))
    assertEquals(200, response.status)
    val first = assertNotNull(response.read()).decodeToString()
    assertEquals("data: 1\n\n", first, "the first part arrives before the server sends the second")
    firstPartRead.countDown()
    val rest = response.collectBody().decodeToString()
    assertEquals("data: 2\n\n", rest)
    assertNull(response.read())
    response.close()
  }

  @Test
  fun cancellingWhileReadingTheBodyEndsTheRead() = blocking {
    val response = transport.send(AIPayHttpRequest("GET", "$base/stall"))
    assertNotNull(response.read())
    val reading = async { response.read() }
    delay(100)
    val started = System.nanoTime()
    reading.cancel()
    assertIs<CancellationException>(thrown { reading.await() })
    assertTrue(System.nanoTime() - started < 5_000_000_000L)
    response.close()
  }

  /** Records every thread that reads or writes a socket the client opens. */
  private class RecordingSocketFactory : SocketFactory() {
    val ioThreads: MutableSet<Thread> = Collections.synchronizedSet(HashSet())

    override fun createSocket(): Socket =
      object : Socket() {
        override fun getInputStream(): InputStream =
          object : FilterInputStream(super.getInputStream()) {
            override fun read(): Int = ioThreads.add(Thread.currentThread()).let { super.read() }

            override fun read(b: ByteArray, off: Int, len: Int): Int = ioThreads.add(Thread.currentThread()).let { super.read(b, off, len) }
          }

        override fun getOutputStream(): OutputStream =
          object : FilterOutputStream(super.getOutputStream()) {
            override fun write(b: Int) = ioThreads.add(Thread.currentThread()).let { out.write(b) }

            override fun write(b: ByteArray, off: Int, len: Int) = ioThreads.add(Thread.currentThread()).let { out.write(b, off, len) }

            override fun flush() = ioThreads.add(Thread.currentThread()).let { out.flush() }
          }
      }

    override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()

    override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
      throw UnsupportedOperationException()
  }

  @Test
  fun closingAnUnfinishedBodyDoesNoSocketIoOnTheCallingThread() = blocking {
    // On Android the caller may be the main thread, where socket I/O throws NetworkOnMainThreadException.
    val sockets = RecordingSocketFactory()
    val transport = OkHttpTransport(OkHttpClient.Builder().socketFactory(sockets).build())
    val response = transport.send(AIPayHttpRequest("GET", "$base/stall"))
    assertNotNull(response.read())
    val reading = async(Dispatchers.Default) { runCatching { response.read() } }
    delay(100)
    val closer = thread(name = "closer") { response.close() }
    closer.join(5_000)
    assertFalse(closer.isAlive, "close() returns at once")
    assertFalse(closer in sockets.ioThreads, "close() did socket I/O on the calling thread")
    // The read in progress ends.
    assertTrue(withTimeout(5_000) { reading.await() }.isFailure)
    response.close() // twice is fine
  }

  @Test
  fun aStreamClosedEarlyDoesNoSocketIoOnTheCollectorsThread() = blocking {
    val sockets = RecordingSocketFactory()
    val transport = OkHttpTransport(OkHttpClient.Builder().socketFactory(sockets).build())
    val client = AIPayClient("$base/stalled", "token-1", transport = transport)
    // take(1) ends the collection while the stream is open: the stream is closed on this thread.
    val first = client.chat.completions.stream(basicParams).take(1).toList()
    assertEquals("Hi", (first.single() as ChatStreamEvent.Delta).text)
    assertFalse(Thread.currentThread() in sockets.ioThreads, "closing did socket I/O on the collector's thread")

    val stream = client.chat.completions.stream(basicParams)
    val closer = thread(name = "stop-button") { stream.close() }
    closer.join(5_000)
    assertFalse(closer.isAlive)
    assertFalse(closer in sockets.ioThreads)
    assertEquals("the ChatStream was closed", assertIs<IllegalStateException>(thrown { stream.toList() }).message)
  }

  @Test
  fun anAppClientThatFollowsRedirectsIsRebuiltNotToFollowThem() = blocking {
    val transport = OkHttpTransport(OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build())
    val redirect = transport.send(AIPayHttpRequest("POST", "$base/redirect", mapOf("Replay-Key" to "secret"), "{}".toByteArray()))
    assertEquals(307, redirect.status)
    redirect.close()
    delay(100)
    assertEquals(listOf("/redirect"), received.map { it.path })
  }

  @Test
  fun aStreamingChatOverTheRealTransport() = blocking {
    val client = AIPayClient(base, "token-1", transport = transport)
    val stream = client.chat.completions.stream(basicParams)
    val (events, error) = collectAll(stream)
    assertNull(error)
    assertEquals(listOf("delta", "receipt"), events.map { it.kind })
    assertEquals("Hi", (events[0] as ChatStreamEvent.Delta).text)
    assertEquals("1234", (events[1] as ChatStreamEvent.Receipt).aipay.costUUsd)
    val recorded = received.take()
    assertEquals("Bearer token-1", recorded.headers["authorization"])
    assertEquals(stream.requestKeys.idempotencyKey, recorded.headers["idempotency-key"])
    assertEquals(true, json(recorded.body.decodeToString())["stream"].boolValue)
  }
}
