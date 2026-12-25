package ai.coswic.aipay

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Review of candidate 9584bf7 (the OkHttp request body written in 8 KiB segments), added by the mobile SDK line in
 * its own copy, not in the candidate: the real OkHttp transport against a raw HTTP/1.1 socket server that can cut
 * a connection in the middle of the request body, or drop it after the whole body without answering.
 */
class UploadReviewTest {
  private class Seen(val headers: Map<String, String>, val sha: String, val bytes: Int, val length: Int)

  private enum class Mode { ANSWER, CUT_MID_BODY, DROP_AFTER_BODY }

  private class Server(private val modes: (Int) -> Mode, private val answer: String) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val connections = AtomicInteger()
    val seen = CopyOnWriteArrayList<Seen>()
    val base: String get() = "http://127.0.0.1:${server.localPort}"

    init {
      thread(isDaemon = true) {
        while (!server.isClosed) {
          val socket = try { server.accept() } catch (e: Exception) { break }
          val mode = modes(connections.getAndIncrement())
          thread(isDaemon = true) { serve(socket, mode) }
        }
      }
    }

    private fun serve(socket: Socket, mode: Mode) {
      socket.use {
        val input = BufferedInputStream(socket.getInputStream())
        while (true) {
          val head = readHead(input) ?: return
          val headers = head.split("\r\n").drop(1).filter { ':' in it }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
          val length = headers["content-length"]?.toInt() ?: 0
          val stopAt = if (mode == Mode.CUT_MID_BODY) minOf(1_048_576, length) else length
          val digest = MessageDigest.getInstance("SHA-256")
          val buffer = ByteArray(65_536)
          var read = 0
          while (read < stopAt) {
            val n = input.read(buffer, 0, minOf(buffer.size, stopAt - read))
            if (n < 0) break
            digest.update(buffer, 0, n)
            read += n
          }
          seen.add(Seen(headers, hex(digest.digest()), read, length))
          if (mode != Mode.ANSWER) {
            socket.setSoLinger(true, 0) // a reset, like a dropped mobile connection
            return
          }
          val body = answer.toByteArray()
          val out = socket.getOutputStream()
          out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
          out.write(body)
          out.flush()
        }
      }
    }

    private fun readHead(input: BufferedInputStream): String? {
      val out = ByteArrayOutputStream()
      val end = "\r\n\r\n".toByteArray()
      var matched = 0
      while (true) {
        val b = input.read()
        if (b < 0) return null
        out.write(b)
        matched = if (b.toByte() == end[matched]) matched + 1 else if (b.toByte() == end[0]) 1 else 0
        if (matched == 4) return out.toString(Charsets.ISO_8859_1)
      }
    }

    override fun close() = server.close()
  }

  /** Records the headers and the SHA-256 of every body the SDK hands to the transport, then sends it for real. */
  private class Tap(private val inner: AIPayHttpTransport) : AIPayHttpTransport {
    val sent = CopyOnWriteArrayList<Pair<Map<String, String>, String>>()

    override suspend fun send(request: AIPayHttpRequest): AIPayHttpResponse {
      sent.add(request.headers to hex(MessageDigest.getInstance("SHA-256").digest(request.body ?: ByteArray(0))))
      return inner.send(request)
    }
  }

  private fun client(server: Server, tap: Tap, sleeps: SleepRecorder = SleepRecorder()) =
    AIPayClient(
      server.base, FakeTokens(), AIPayClient.Options(), tap,
      AIPayEnvironment(now = System::currentTimeMillis, sleep = { sleeps.record(it) }, jitterMillis = { 0 }),
    )

  private val transcription =
    """{"model":"m","aipay":$RECEIPT_JSON,"text":"hello","usage":{"type":"duration","seconds":1}}"""
  private val keys = RequestKeys("review-upload-key-0001", "review-replay-key-abcdefghijklmnop")

  private fun audio(): TranscriptionAudio = TranscriptionAudio(ByteArray(18_000_000) { (it * 31 + 7).toByte() }, "wav")

  @Test
  fun theMaximumRecordingArrivesByteForByteInOneRequest() = blocking {
    Server({ Mode.ANSWER }, transcription).use { server ->
      val tap = Tap(OkHttpTransport())
      val result = client(server, tap).audio.transcriptions.create("m", audio())
      assertEquals("hello", result.text)
      assertEquals(1, server.connections.get())
      val seen = server.seen.single()
      assertTrue(seen.length in 24_000_000..24_000_200, "body length ${seen.length}")
      assertEquals(seen.length, seen.bytes)
      assertEquals(tap.sent.single().second, seen.sha)
      println("REVIEW full upload: ${seen.length} bytes arrived intact in one request")
    }
  }

  @Test
  fun anUploadCutMidBodyIsNotResentAndKeepsItsKeysForTheCallersResend() = blocking {
    Server({ if (it == 0) Mode.CUT_MID_BODY else Mode.ANSWER }, transcription).use { server ->
      val tap = Tap(OkHttpTransport())
      val api = client(server, tap).audio.transcriptions
      val input = audio()
      val error = assertFailsWith<Exception> {
        api.create("m", input, idempotencyKey = keys.idempotencyKey, replayKey = keys.replayKey)
      }
      Thread.sleep(1_500) // nothing is sent again later either
      assertEquals(1, server.connections.get(), "connections after the cut")
      assertEquals(1, server.seen.size)
      assertTrue(server.seen.single().bytes < server.seen.single().length, "the server saw a partial body")
      assertEquals(keys, requestKeysOf(error))
      // The caller resends the same content with the same keys (README "Upload retries").
      val result = api.create("m", input, idempotencyKey = keys.idempotencyKey, replayKey = keys.replayKey)
      assertEquals("hello", result.text)
      assertEquals(2, server.connections.get())
      val second = server.seen[1]
      assertEquals(keys.idempotencyKey, second.headers["idempotency-key"])
      assertEquals(keys.replayKey, second.headers["replay-key"])
      assertEquals(second.length, second.bytes)
      assertEquals(tap.sent[0].second, tap.sent[1].second, "the resend carries exactly the same bytes")
      assertEquals(tap.sent[1].second, second.sha)
      println("REVIEW cut mid-body: ${error::class.simpleName} (${error.cause?.javaClass?.simpleName}): one connection, keys kept; the same-key resend arrived intact")
    }
  }

  @Test
  fun aResponseLostAfterTheWholeUploadIsNotResent() = blocking {
    Server({ Mode.DROP_AFTER_BODY }, transcription).use { server ->
      val tap = Tap(OkHttpTransport())
      val error = assertFailsWith<Exception> {
        client(server, tap).audio.transcriptions
          .create("m", audio(), idempotencyKey = keys.idempotencyKey, replayKey = keys.replayKey)
      }
      Thread.sleep(1_500)
      assertEquals(1, server.connections.get())
      assertEquals(server.seen.single().length, server.seen.single().bytes, "the server got the whole body")
      assertEquals(keys, requestKeysOf(error))
      println("REVIEW dropped after body: ${error::class.simpleName} (${error.cause?.javaClass?.simpleName}): one connection, keys kept")
    }
  }

  @Test
  fun chatResendsACutVideoUploadOnlyWithTheSameKeysAndBytes() = blocking {
    Server({ Mode.CUT_MID_BODY }, COMPLETION_JSON).use { server ->
      val tap = Tap(OkHttpTransport())
      val sleeps = SleepRecorder()
      val mp4 = Base64.getEncoder().encodeToString(ByteArray(5 * 1024 * 1024) { (it % 251).toByte() })
      val params = ChatParams(
        model = "fake/fake-mini",
        messages = listOf(
          ChatMessage.user(
            listOf(ChatContentPart.Text("What happens first?"), ChatContentPart.VideoUrl("data:video/mp4;base64,$mp4")),
          ),
        ),
        maxTokens = 16,
      )
      val error = assertFailsWith<Exception> { client(server, tap, sleeps).chat.completions.create(params) }
      Thread.sleep(1_000)
      assertEquals(3, server.connections.get(), "one send plus maxRetries (2) resends")
      assertEquals(3, tap.sent.size)
      val ids = tap.sent.map { it.first["Idempotency-Key"] }.toSet()
      assertEquals(1, ids.size, "every resend uses the same Idempotency-Key")
      assertEquals(1, tap.sent.map { it.second }.toSet().size, "every resend carries the same bytes")
      assertEquals(requestKeysOf(error)?.idempotencyKey, ids.single())
      assertEquals(2, sleeps.millis.size)
      println("REVIEW chat cut: ${error::class.simpleName}: 3 connections, one Idempotency-Key, identical bytes; backoff ${sleeps.millis}")
    }
  }
}

private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
