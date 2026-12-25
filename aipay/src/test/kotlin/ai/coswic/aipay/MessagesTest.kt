package ai.coswic.aipay

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val counts = """{"input_tokens":3,"output_tokens":5,"cache_creation_input_tokens":0,"cache_read_input_tokens":11}"""
private const val bill = """{"usage_event_id":"u1","cost_uusd":"17","currency":"USD","request_id":"r"}"""
private const val original = """{"type":"message","model":"vendor/model","id":"msg_1","role":"assistant","content":[{"type":"text","text":"甲","citations":[{"cited_text":"甲"}]}],"stop_reason":"end_turn","stop_sequence":null,"usage":$counts,"aipay":$bill}"""
private const val receiptOnly = """{"type":"aipay_receipt","id":"msg_1","model":"vendor/model","aipay":{"usage_event_id":"u1","cost_uusd":"17","currency":"USD","request_id":"r","replayed":true,"note":"receipt only"}}"""
private const val start = """{"type":"message_start","message":{"type":"message","usage":$counts}}"""
private const val openBlock = """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""
private const val change = """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"甲"}}"""
private const val closeBlock = """{"type":"content_block_stop","index":0}"""
private const val delta = """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":$counts,"aipay":$bill}"""
private const val stop = """{"type":"message_stop"}"""

private fun params(id: String? = null, replay: String? = null) = MessagesParams(
  model = "vendor/model",
  messages = listOf(json("""{"role":"user","content":"問題"}""").objectValue!!),
  maxTokens = 1024,
  system = json(""""Brief""""),
  cacheControl = json("""{"type":"ephemeral"}""").objectValue,
  thinking = json("""{"type":"disabled"}""").objectValue,
  tools = listOf(json("""{"name":"x","input_schema":{"type":"object"}}""").objectValue!!),
  toolChoice = json("""{"type":"auto","disable_parallel_tool_use":false}""").objectValue,
  provider = ProviderPrivacy.ZERO_DATA_RETENTION_AND_DENY_COLLECTION,
  temperature = 0.0,
  topP = 0.5,
  topK = 0,
  stopSequences = listOf("END"),
  outputConfig = json("""{"effort":"low"}""").objectValue,
  metadata = json("""{"user_id":null}""").objectValue,
  idempotencyKey = id,
  replayKey = replay,
)

class MessagesTest {
  @Test
  fun wire() = blocking {
    val http = MockTransport { _, _ -> jsonResponse(200, original) }
    val message = makeClient(http, options = AIPayClient.Options(autoReplayKey = true)).messages.create(params())
    val req = http.requests.single()
    assertEquals("POST", req.method)
    assertTrue(req.url.endsWith("/v1/messages"))
    assertEquals("2023-06-01", req.header("anthropic-version"))
    assertEquals("Bearer token-abc", req.header("authorization"))
    assertEquals(message.requestKeys.idempotencyKey, req.header("idempotency-key"))
    assertEquals(assertNotNull(message.requestKeys.replayKey), req.header("replay-key"))
    assertEquals(1024, message.requestKeys.sentOutputLimits?.maxTokens)
    val payload = parseJson(req.body!!)
    assertEquals(json("""{
      "model":"vendor/model","messages":[{"role":"user","content":"問題"}],
      "max_tokens":1024,"stream":false,"system":"Brief","cache_control":{"type":"ephemeral"},
      "thinking":{"type":"disabled"},"tools":[{"name":"x","input_schema":{"type":"object"}}],
      "tool_choice":{"type":"auto","disable_parallel_tool_use":false},
      "temperature":0.0,"top_p":0.5,"top_k":0,"stop_sequences":["END"],
      "provider":{"zdr":true,"data_collection":"deny"},
      "output_config":{"effort":"low"},"metadata":{"user_id":null}
    }"""), payload)
    assertEquals(11L, message.usage?.cacheReadInputTokens)
    assertEquals("17", message.aipay.costUUsd)
    assertEquals("甲", message.content?.first()["citations"].arrayValue?.first()["cited_text"].stringValue)
  }

  @Test
  fun fragmentedStreamAndEarlyClose() = blocking {
    val frames = listOf(start, """{"type":"ping"}""", """{"type":"future_event"}""", openBlock, change, closeBlock, delta, stop)
    val bytes = frames.joinToString("") { "event: item\r\ndata:$it\r\n\r\n" }.encodeToByteArray()
    for (early in listOf(true, false)) {
      val response = FakeResponse(200, mapOf("content-type" to "text/event-stream"), bytes.map { byteArrayOf(it) })
      val http = MockTransport { _, _ -> response }
      val stream = makeClient(http).messages.stream(params())
      assertNull(stream.requestKeys.replayKey)
      assertEquals(true, parseJson(http.requests.single().body!!)["stream"].boolValue)
      if (early) {
        assertEquals("message_start", stream.first().type)
      } else {
        val events = stream.toList()
        assertEquals(listOf("message_start", "content_block_start", "content_block_delta", "content_block_stop",
          "message_delta", "message_stop"), events.map { it.type })
        assertEquals("甲", events[2].delta["text"].stringValue)
        assertEquals(5L, events[4].usage?.outputTokens)
        assertEquals("u1", events[4].aipay?.usageEventId)
      }
      assertTrue(response.closed)
      assertFailsWith<IllegalStateException> { stream.toList() }
    }
  }

  @Test
  fun truncatedToolStreamRetainsReceipt() = blocking {
    val frames = listOf(
      start,
      """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"a","name":"x","input":{}}}""",
      """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"city\":\"San Fr"}}""",
      closeBlock, delta.replace("end_turn", "max_tokens"), stop,
    )
    val bytes = frames.joinToString("") { "data:$it\n\n" }.encodeToByteArray()
    val response = FakeResponse(200, mapOf("content-type" to "text/event-stream"), listOf(bytes))
    val http = MockTransport { _, _ -> response }
    val events = makeClient(http).messages.stream(params()).toList()
    assertEquals(6, events.size)
    assertEquals("""{"city":"San Fr""", events[2].delta["partial_json"].stringValue)
    assertEquals("max_tokens", events[4].delta["stop_reason"].stringValue)
    assertEquals("u1", events[4].aipay?.usageEventId)
    assertEquals("message_stop", events[5].type)
  }

  @Test
  fun recoverJson() = blocking {
    val recovered = original.replace("\"usage_event_id\":", "\"replayed\":true,\"usage_event_id\":")
    for (raw in listOf(receiptOnly, recovered)) {
      val http = MockTransport { _, _ -> jsonResponse(200, raw) }
      val replay = "abcXYZ0123456789example_-replay-key"
      val stream = makeClient(http).messages.stream(params("same", replay))
      val event = stream.toList().single()
      assertEquals("replay", event.type)
      assertEquals(stream.requestKeys, event.replay?.requestKeys)
      assertEquals(raw == receiptOnly, event.replay?.receiptOnly)
      assertEquals(replay, http.requests.single().header("replay-key"))
    }
  }

  @Test
  fun rejectsUnexpectedJsonForStream() = blocking {
    for (raw in listOf(original, receiptOnly.replace("vendor/model", "wrong"),
      receiptOnly.replace("\"request_id\":\"r\"", "\"request_id\":\"\""))) {
      val http = MockTransport { _, _ -> jsonResponse(200, raw) }
      val failure = assertFailsWith<AIPayTransportError> { makeClient(http).messages.stream(params()) }
      assertEquals(1024, requestKeysOf(failure)?.sentOutputLimits?.maxTokens)
    }
  }

  @Test
  fun brokenStreamNeverSettles() = blocking {
    val cases = listOf(
      listOf(start, stop), listOf(start, delta), listOf(start, change),
      listOf(start, openBlock, delta, stop), listOf(start, delta, delta, stop),
      listOf(start, "[DONE]"), listOf(start, """{"type":"error","error":{"code":"provider_error"}}"""),
    )
    for (input in cases) {
      val response = sseResponse(listOf(sseBody(*input.toTypedArray())))
      val http = MockTransport { _, _ -> response }
      val stream = makeClient(http).messages.stream(params())
      val failure = assertFailsWith<Exception> { stream.toList() }
      assertTrue(failure is StreamTruncatedError || failure is AIPayApiError)
      assertEquals(stream.requestKeys, requestKeysOf(failure))
      assertTrue(response.closed)
      assertEquals(1, http.requests.size)
    }
  }

  @Test
  fun noAutomaticResubmission() = blocking {
    val cases = listOf<() -> FakeResponse>(
      { errorResponse(429, "rate_limited") }, { jsonResponse(200, "{}") },
      { sseResponse(emptyList()) }, { throw IOException("lost") },
    )
    for (respond in cases) {
      val http = MockTransport { _, _ -> respond() }
      val error = assertFailsWith<Exception> { makeClient(http).messages.create(params()) }
      assertEquals(http.requests.single().header("idempotency-key"), requestKeysOf(error)?.idempotencyKey)
    }
    val http = MockTransport { _, _ -> jsonResponse(200, original) }
    assertFailsWith<IllegalArgumentException> { makeClient(http).messages.create(params(null, "bad")) }
    assertTrue(http.requests.isEmpty())
  }
}
