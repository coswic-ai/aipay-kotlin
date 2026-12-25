package ai.coswic.aipay

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val original = """{"id":"resp_1","model":"vendor/model","object":"response","store":false,"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"甲"}]}],"aipay":{"usage_event_id":"u1","cost_uusd":"17","currency":"USD","request_id":"r"},"usage":{"input_tokens":11,"output_tokens":2,"total_tokens":13}}"""
private const val receiptOnly = """{"type":"aipay_receipt","model":"vendor/model","id":"resp_1","aipay":{"usage_event_id":"u1","cost_uusd":"17","currency":"USD","request_id":"r","replayed":true,"note":"receipt only"}}"""
private const val created = """{"type":"response.created","sequence_number":0,"response":{"id":"resp_1","model":"vendor/model","object":"response","store":false,"status":"in_progress"}}"""
private const val future = """{"type":"response.future_event","sequence_number":1}"""
private const val delta = """{"type":"response.output_text.delta","sequence_number":2,"delta":"甲"}"""
private const val complete = """{"type":"response.completed","sequence_number":3,"response":{"id":"resp_1","model":"vendor/model","object":"response","store":false,"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"甲"}]}],"aipay":{"usage_event_id":"u1","cost_uusd":"17","currency":"USD","request_id":"r"},"usage":{"input_tokens":11,"output_tokens":2,"total_tokens":13}}}"""
private const val partial = """{"type":"response.incomplete","sequence_number":3,"response":{"id":"resp_1","model":"vendor/model","object":"response","store":false,"status":"incomplete","output":[{"type":"message","content":[{"type":"output_text","text":"甲"}]}],"aipay":{"usage_event_id":"u1","cost_uusd":"17","currency":"USD","request_id":"r"},"usage":{"input_tokens":11,"output_tokens":2,"total_tokens":13},"incomplete_details":{"reason":"max_output_tokens"}}}"""
private const val mismatch = """{"type":"response.completed","sequence_number":3,"response":{"id":"resp_2","model":"vendor/model","object":"response","store":false,"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"甲"}]}],"aipay":{"usage_event_id":"u1","cost_uusd":"17","currency":"USD","request_id":"r"},"usage":{"input_tokens":11,"output_tokens":2,"total_tokens":13}}}"""
private const val badUsage = """{"type":"response.completed","sequence_number":3,"response":{"id":"resp_1","model":"vendor/model","object":"response","store":false,"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"甲"}]}],"aipay":{"usage_event_id":"u1","cost_uusd":"17","currency":"USD","request_id":"r"},"usage":{"input_tokens":11,"output_tokens":2,"total_tokens":9}}}"""
private const val failed = """{"type":"response.failed","sequence_number":3}"""
private const val expectedBody = """{"model":"vendor/model","input":"問題","instructions":"Brief","max_output_tokens":256,"stream":false,"store":false,"background":false,"previous_response_id":null,"temperature":0.0,"top_p":0.5,"top_k":0,"frequency_penalty":0.0,"presence_penalty":0.25,"stop":["END"],"tools":[{"type":"function","name":"weather"}],"tool_choice":{"type":"function","name":"weather"},"parallel_tool_calls":false,"text":{"format":{"type":"text"}},"metadata":{"project":"test"},"service_tier":"default","truncation":"disabled","reasoning":{"effort":"low"},"modalities":["text"],"include":["message.output_text.logprobs"],"top_logprobs":1,"max_tool_calls":1,"cache_control":{"type":"ephemeral"},"provider":{"zdr":true,"data_collection":"deny"},"user":"sample","prompt_cache_key":"sample","prompt_cache_retention":"24h","prompt_cache_options":{},"safety_identifier":"sample","session_id":"sample","trace":{"trace_id":"local"},"stream_options":{"include_obfuscation":false},"access_programs":null,"context_management":null,"conversation":null,"debug":null,"deferred_tools":null,"image_config":null,"models":null,"plugins":null,"prompt":null,"route":null,"stop_server_tools_when":null}"""

private fun params() = ResponsesParams(
  model = "vendor/model",
  input = json(""""問題""""),
  instructions = "Brief",
  maxOutputTokens = 256,
  store = false,
  background = false,
  previousResponseId = json("""null"""),
  temperature = 0.0,
  topP = 0.5,
  topK = 0,
  frequencyPenalty = 0.0,
  presencePenalty = 0.25,
  stop = json("""["END"]"""),
  tools = listOf(json("""{"type":"function","name":"weather"}""").objectValue!!),
  toolChoice = json("""{"type":"function","name":"weather"}"""),
  parallelToolCalls = false,
  text = json("""{"format":{"type":"text"}}""").objectValue,
  metadata = json("""{"project":"test"}""").objectValue,
  serviceTier = "default",
  truncation = "disabled",
  reasoning = json("""{"effort":"low"}""").objectValue,
  modalities = listOf("text"),
  include = listOf("message.output_text.logprobs"),
  topLogprobs = 1,
  maxToolCalls = 1,
  cacheControl = json("""{"type":"ephemeral"}""").objectValue,
  user = "sample",
  promptCacheKey = "sample",
  promptCacheRetention = "24h",
  promptCacheOptions = json("""{}""").objectValue!!,
  safetyIdentifier = "sample",
  sessionId = "sample",
  trace = json("""{"trace_id": "local"}""").objectValue!!,
  streamOptions = json("""{"include_obfuscation": false}""").objectValue!!,
  accessPrograms = json("""null"""),
  contextManagement = json("""null"""),
  conversation = json("""null"""),
  debug = json("""null"""),
  deferredTools = json("""null"""),
  imageConfig = json("""null"""),
  models = json("""null"""),
  plugins = json("""null"""),
  prompt = json("""null"""),
  route = json("""null"""),
  stopServerToolsWhen = json("""null"""),
  provider = ProviderPrivacy.ZERO_DATA_RETENTION_AND_DENY_COLLECTION,
)

private fun events(frames: List<String>): FakeResponse {
  val bytes = frames.joinToString("") { "event: item\r\ndata: $it\r\n\r\n" }.encodeToByteArray()
  return FakeResponse(200, mapOf("content-type" to "text/event-stream"), bytes.map { byteArrayOf(it) })
}

class ResponsesTest {
  @Test
  fun wire() = blocking {
    val http = MockTransport { _, _ -> jsonResponse(200, original) }
    val options = AIPayClient.Options(autoReplayKey = true)
    val result = makeClient(http, options = options).responses.create(params())
    val req = http.requests.single()
    assertEquals("POST", req.method)
    assertTrue(req.url.endsWith("/v1/responses"))
    assertNull(req.header("anthropic-version"))
    assertEquals("Bearer token-abc", req.header("authorization"))
    assertEquals(result.requestKeys.idempotencyKey, req.header("idempotency-key"))
    assertEquals(assertNotNull(result.requestKeys.replayKey), req.header("replay-key"))
    assertEquals(256, result.requestKeys.sentOutputLimits?.maxOutputTokens)
    assertNull(result.requestKeys.sentOutputLimits?.maxTokens)
    assertEquals(json(expectedBody), parseJson(req.body!!))
    assertEquals(13L, result.usage?.totalTokens)
    assertEquals("17", result.aipay.costUUsd)
    assertEquals("message", result.output?.first()["type"].stringValue)
  }

  @Test
  fun stream() = blocking {
    for (end in listOf(complete, partial)) {
      val source = events(listOf(created, future, delta, end, "[DONE]"))
      val http = MockTransport { _, _ -> source }
      val stream = makeClient(http).responses.stream(params())
      val frames = stream.toList()
      val status = if (end == complete) "completed" else "incomplete"
      assertEquals(listOf("response.created", "response.future_event", "response.output_text.delta", "response.$status"), frames.map { it.type })
      assertEquals("甲", frames[2].delta)
      assertEquals(status, frames.last().response?.status)
      assertEquals("17", frames.last().aipay?.costUUsd)
      assertEquals(stream.requestKeys, frames.last().response?.requestKeys)
      assertTrue(source.closed)
      assertEquals(1, http.requests.size)
      assertFailsWith<IllegalStateException> { stream.toList() }
    }
  }

  @Test
  fun earlyCancellation() = blocking {
    val source = events(listOf(created, future, delta, complete, "[DONE]"))
    val http = MockTransport { _, _ -> source }
    val first = makeClient(http).responses.stream(params()).first()
    assertEquals("response.created", first.type)
    assertTrue(source.closed)
  }

  @Test
  fun replay() = blocking {
    val http = MockTransport { _, _ -> jsonResponse(200, receiptOnly) }
    val frame = makeClient(http).responses.stream(params()).toList().single()
    assertEquals("replay", frame.type)
    assertEquals(true, frame.response?.receiptOnly)
    assertNull(frame.response?.output)
    assertEquals(true, frame.aipay?.replayed)
  }

  @Test
  fun brokenStream() = blocking {
    for (tail in listOf(
      emptyList(), listOf("[DONE]"), listOf(complete), listOf(complete, complete, "[DONE]"),
      listOf(mismatch, "[DONE]"), listOf(badUsage, "[DONE]"), listOf(failed), listOf(created), listOf(delta),
    )) {
      val source = events(listOf(created, future, delta) + tail)
      val http = MockTransport { _, _ -> source }
      val stream = makeClient(http).responses.stream(params())
      val failure = assertFailsWith<Exception> { stream.collect { assertNull(it.aipay) } }
      assertTrue(failure is StreamTruncatedError || failure is AIPayApiError)
      assertEquals(stream.requestKeys, requestKeysOf(failure))
      assertTrue(source.closed)
      assertEquals(1, http.requests.size)
    }
  }

  @Test
  fun noRetry() = blocking {
    val http = MockTransport { _, _ -> jsonResponse(503, "{}") }
    val error = assertFailsWith<Exception> { makeClient(http).responses.create(params()) }
    assertEquals(http.requests.single().header("idempotency-key"), requestKeysOf(error)?.idempotencyKey)
    assertEquals(256, requestKeysOf(error)?.sentOutputLimits?.maxOutputTokens)
  }
}
