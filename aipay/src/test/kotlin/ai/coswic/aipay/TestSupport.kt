package ai.coswic.aipay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import kotlin.test.fail

/** Runs a test body with a 30-second limit (JUnit 4 wants a void method). */
fun blocking(block: suspend CoroutineScope.() -> Unit) {
  runBlocking { withTimeout(30_000) { block() } }
}

/** A scripted HTTP transport: records every request and answers through [handler]. */
class MockTransport(private val handler: suspend (AIPayHttpRequest, Int) -> AIPayHttpResponse) : AIPayHttpTransport {
  private val lock = Any()
  private val recorded = ArrayList<AIPayHttpRequest>()

  val requests: List<AIPayHttpRequest> get() = synchronized(lock) { recorded.toList() }

  fun requests(path: String): List<AIPayHttpRequest> = requests.filter { it.path == path }

  override suspend fun send(request: AIPayHttpRequest): AIPayHttpResponse {
    val index = synchronized(lock) {
      recorded.add(request)
      recorded.size - 1
    }
    return handler(request, index)
  }

  companion object {
    /** Answers the requests in order with [responses] (the last one repeats). */
    fun of(vararg responses: () -> AIPayHttpResponse): MockTransport =
      MockTransport { _, index -> responses[minOf(index, responses.size - 1)]() }
  }
}

/** A response whose body arrives as [chunks], optionally failing at the end. */
class FakeResponse(
  override val status: Int,
  headers: Map<String, String>,
  chunks: List<ByteArray>,
  private val failure: Exception? = null,
) : AIPayHttpResponse {
  private val headers = headers.mapKeys { it.key.lowercase() }
  private val queue = ArrayDeque(chunks)

  @Volatile
  var closed = false
    private set

  override fun header(name: String): String? = headers[name.lowercase()]

  override suspend fun read(): ByteArray? {
    synchronized(queue) { queue.removeFirstOrNull() }?.let { return it }
    failure?.let { throw it }
    return null
  }

  override fun close() {
    closed = true
  }
}

fun jsonResponse(status: Int, json: String, headers: Map<String, String> = emptyMap()): FakeResponse =
  FakeResponse(status, mapOf("Content-Type" to "application/json") + headers, listOf(json.toByteArray()))

fun errorResponse(status: Int, code: String, details: String = "{}", headers: Map<String, String> = emptyMap()): FakeResponse =
  jsonResponse(
    status,
    """{"error":{"code":"$code","message":"$code message","request_id":"req-e","details":$details}}""",
    headers,
  )

/** An SSE response whose body arrives as [chunks] (raw text), optionally failing at the end. */
fun sseResponse(chunks: List<String>, failure: Exception? = null): FakeResponse =
  FakeResponse(200, mapOf("Content-Type" to "text/event-stream; charset=utf-8"), chunks.map { it.toByteArray() }, failure)

/** `data: <payload>\n\n` for each payload. */
fun sseBody(vararg payloads: String): String = payloads.joinToString("") { "data: $it\n\n" }

fun chunkFrame(delta: String, logprobs: String = "null", finishReason: String = "null"): String =
  """{"id":"chatcmpl_s","object":"chat.completion.chunk","model":"fake/fake-mini","choices":[{"index":0,"delta":$delta,"logprobs":$logprobs,"finish_reason":$finishReason}]}"""

const val RECEIPT_JSON =
  """{"usage_event_id":"ue_1","hold_id":"h_1","amount_max_uusd":"5000","cost_uusd":"1234","breakdown":{"provider_cost_uusd":"1000","platform_fee_uusd":"134","app_margin_uusd":"100"},"currency":"USD","clamped":false,"replayed":false,"request_id":"req-1","total_charged_uusd":"1234","settlement_state":"settled"}"""

fun receiptFrame(finishReason: String = "\"stop\""): String =
  """{"id":"chatcmpl_s","object":"chat.completion.chunk","model":"fake/fake-mini","choices":[{"index":0,"delta":{},"logprobs":null,"finish_reason":$finishReason}],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5},"aipay":$RECEIPT_JSON}"""

const val COMPLETION_JSON =
  """{"id":"chatcmpl_1","object":"chat.completion","model":"fake/fake-mini","choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4},"aipay":$RECEIPT_JSON}"""

const val MODELS_JSON = """
  {"object":"list","data":[
    {"id":"fake/fake-mini","object":"model","owned_by":"fake","expiration_date":"2027-01-14","aipay":{"stop_selling_at":"2027-01-13T00:00:00.000Z",
      "operation":"chat","availability":{"status":"available","checked_at":"2026-12-18T00:00:00Z"},
      "prices_per_million_uusd":{"in_tok":"150000","out_tok":"600000"},
      "pricing_policy":"reference_markup_v1","markup_bps":1200,
      "default_max_output_tokens":1024,"hard_max_output_tokens":4096,
      "currency":"USD","pricing_version":1,"effective_from":"2026-01-01T00:00:00Z",
      "input_modalities":["text","image"],"output_modalities":["text"],
      "capabilities":{"tool_choice_modes":["auto","function"],"messages_api":{"tool_choice_modes":["auto","tool"],"endpoint":"/v1/messages","stream":true,"text_documents":true,"citations":"if_returned"},"inputs":["text","image"],"outputs":["text"],"parameters":{"tools":true,"tool_choice":true,"parallel_tool_calls":false,"response_format_json_object":true,"response_format_json_schema":false,"logprobs":false,"top_logprobs":false}}}},
    {"id":"fake/embed","object":"model","aipay":{"operation":"embeddings","availability":{"status":"unavailable","reason":"upstream_down"},"prices_per_million_uusd":{"in_tok":"20000"}}}
  ]}
  """

/** Records requested sleeps instead of sleeping. */
class SleepRecorder {
  private val recorded = ArrayList<Long>()

  val millis: List<Long> get() = synchronized(recorded) { recorded.toList() }

  fun record(millis: Long) {
    synchronized(recorded) { recorded.add(millis) }
  }
}

/** A clock the test moves by hand (epoch milliseconds). */
class TestClock(start: Long = 1_800_000_000_000L) {
  @Volatile
  var now: Long = start
    private set

  fun advanceSeconds(seconds: Long) {
    synchronized(this) { now += seconds * 1000 }
  }
}

/** A token provider that counts renewals. */
class FakeTokens(private var token: String = "token-abc", private val renewable: Boolean = true) : AIPayAccessTokenProvider {
  @Volatile
  var refreshCount = 0
    private set

  override suspend fun accessToken(): String = synchronized(this) { token }

  override suspend fun refreshAfterUnauthorized(rejectedAccessToken: String): String? =
    synchronized(this) {
      if (!renewable) return null
      refreshCount += 1
      token = "token-renewed-$refreshCount"
      token
    }
}

/** A token provider whose renewal fails with [error]. */
class FailingRenewal(private val error: Exception) : AIPayAccessTokenProvider {
  override suspend fun accessToken(): String = "token-abc"

  override suspend fun refreshAfterUnauthorized(rejectedAccessToken: String): String? = throw error
}

fun makeClient(
  transport: MockTransport,
  tokens: AIPayAccessTokenProvider = FakeTokens(),
  options: AIPayClient.Options = AIPayClient.Options(),
  sleeps: SleepRecorder = SleepRecorder(),
  clock: TestClock = TestClock(),
): AIPayClient =
  AIPayClient(
    "https://api.aipay.test", tokens, options, transport,
    AIPayEnvironment(now = { clock.now }, sleep = { sleeps.record(it) }, jitterMillis = { 0 }),
  )

val basicParams = ChatParams(model = "fake/fake-mini", messages = listOf(ChatMessage.user("hello")))

val AIPayHttpRequest.path: String get() = URI(url).path

val AIPayHttpRequest.json: JsonElement? get() = body?.let { parseJson(it) }

/** The form fields of an `application/x-www-form-urlencoded` body. */
val AIPayHttpRequest.form: Map<String, String>
  get() {
    val text = body?.decodeToString() ?: ""
    return text.split('&').filter { it.isNotEmpty() }.associate { pair ->
      val name = pair.substringBefore('=')
      val value = pair.substringAfter('=', "")
      URLDecoder.decode(name, "UTF-8") to URLDecoder.decode(value, "UTF-8")
    }
  }

fun json(text: String): JsonElement = parseJson(text) ?: fail("not JSON: $text")

/** The decoded query parameters of a URL (read independently of the SDK's own parser). */
fun queryOf(url: String): Map<String, String> {
  val query = URI(url).rawQuery ?: return emptyMap()
  return query.split('&').filter { it.isNotEmpty() }.associate {
    URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
  }
}

/** Runs [block] and returns what it throws (fails the test when it returns). */
suspend fun thrown(block: suspend () -> Any?): Throwable {
  val result =
    try {
      block()
    } catch (e: Throwable) {
      return e
    }
  fail("expected an exception, got $result")
}

/** Collects every event of a stream, then the error that ended it (null when it ended normally). */
suspend fun collectAll(stream: ChatStream): Pair<List<ChatStreamEvent>, Throwable?> {
  val events = ArrayList<ChatStreamEvent>()
  return try {
    stream.collect { events.add(it) }
    events to null
  } catch (e: Throwable) {
    events to e
  }
}

val ChatStreamEvent.kind: String
  get() =
    when (this) {
      is ChatStreamEvent.Delta -> "delta"
      is ChatStreamEvent.Audio -> "audio"
      is ChatStreamEvent.Annotations -> "annotations"
      is ChatStreamEvent.ToolCalls -> "tool_calls"
      is ChatStreamEvent.Refusal -> "refusal"
      is ChatStreamEvent.Reasoning -> "reasoning"
      is ChatStreamEvent.Logprobs -> "logprobs"
      is ChatStreamEvent.Receipt -> "receipt"
      is ChatStreamEvent.Replay -> "replay"
    }

class NetworkLost : IOException("connection lost")

val testConfig = ConnectConfig(
  authOrigin = "https://auth.aipay.test",
  clientId = "client-123",
  redirectUri = "com.example.aidd:/oauth/callback",
)

/** The token endpoint's JSON. */
fun tokenJson(access: String, refresh: String? = null, id: String? = null, expiresIn: Int = 900): String {
  val fields = mutableListOf(""""access_token":"$access"""", """"token_type":"bearer"""", """"expires_in":$expiresIn""")
  fields.add(""""scope":"openid email ai.chat.create wallet.charge offline_access"""")
  refresh?.let { fields.add(""""refresh_token":"$it"""") }
  id?.let { fields.add(""""id_token":"$it"""") }
  return "{" + fields.joinToString(",") + "}"
}
