package ai.coswic.aipay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A stateless Responses request. Use a JSON string or an array of input items.
 * Repeat the conversation on each turn, with store and background omitted or false.
 * Only an absent or null previous response identifier is supported.
 */
class ResponsesParams(
  val model: String,
  val input: JsonElement,
  val instructions: String? = null,
  val maxOutputTokens: Int? = null,
  val store: Boolean? = null,
  val background: Boolean? = null,
  val previousResponseId: JsonElement? = null,
  val temperature: Double? = null,
  val topP: Double? = null,
  val topK: Int? = null,
  val stop: JsonElement? = null,
  val frequencyPenalty: Double? = null,
  val presencePenalty: Double? = null,
  val provider: ProviderPrivacy? = null,
  val serviceTier: String? = null,
  val metadata: JsonObject? = null,
  val reasoning: JsonObject? = null,
  val text: JsonObject? = null,
  val tools: List<JsonObject>? = null,
  val toolChoice: JsonElement? = null,
  val parallelToolCalls: Boolean? = null,
  val truncation: String? = null,
  val include: List<String>? = null,
  val topLogprobs: Int? = null,
  val modalities: List<String>? = null,
  val maxToolCalls: Int? = null,
  val cacheControl: JsonObject? = null,
  val user: String? = null,
  val promptCacheKey: String? = null,
  val promptCacheRetention: String? = null,
  val promptCacheOptions: JsonObject? = null,
  val safetyIdentifier: String? = null,
  val sessionId: String? = null,
  val trace: JsonObject? = null,
  val streamOptions: JsonObject? = null,
  val accessPrograms: JsonElement? = null,
  val contextManagement: JsonElement? = null,
  val conversation: JsonElement? = null,
  val debug: JsonElement? = null,
  val deferredTools: JsonElement? = null,
  val imageConfig: JsonElement? = null,
  val models: JsonElement? = null,
  val plugins: JsonElement? = null,
  val prompt: JsonElement? = null,
  val route: JsonElement? = null,
  val stopServerToolsWhen: JsonElement? = null,
  val idempotencyKey: String? = null,
  val replayKey: String? = null,
) {
  internal fun body(stream: Boolean): ByteArray =
    buildJsonObject {
      put("model", model)
      put("input", input)
      put("stream", stream)
      instructions?.let { put("instructions", it) }
      maxOutputTokens?.let { put("max_output_tokens", it) }
      store?.let { put("store", it) }
      background?.let { put("background", it) }
      previousResponseId?.let { put("previous_response_id", it) }
      temperature?.let { put("temperature", it) }
      topP?.let { put("top_p", it) }
      topK?.let { put("top_k", it) }
      stop?.let { put("stop", it) }
      frequencyPenalty?.let { put("frequency_penalty", it) }
      presencePenalty?.let { put("presence_penalty", it) }
      provider?.let { put("provider", it.toJson()) }
      serviceTier?.let { put("service_tier", it) }
      metadata?.let { put("metadata", it) }
      reasoning?.let { put("reasoning", it) }
      text?.let { put("text", it) }
      tools?.let { put("tools", JsonArray(it)) }
      toolChoice?.let { put("tool_choice", it) }
      parallelToolCalls?.let { put("parallel_tool_calls", it) }
      truncation?.let { put("truncation", it) }
      include?.let { put("include", JsonArray(it.map(::JsonPrimitive))) }
      topLogprobs?.let { put("top_logprobs", it) }
      modalities?.let { put("modalities", JsonArray(it.map(::JsonPrimitive))) }
      maxToolCalls?.let { put("max_tool_calls", it) }
      cacheControl?.let { put("cache_control", it) }
      user?.let { put("user", it) }
      promptCacheKey?.let { put("prompt_cache_key", it) }
      promptCacheRetention?.let { put("prompt_cache_retention", it) }
      promptCacheOptions?.let { put("prompt_cache_options", it) }
      safetyIdentifier?.let { put("safety_identifier", it) }
      sessionId?.let { put("session_id", it) }
      trace?.let { put("trace", it) }
      streamOptions?.let { put("stream_options", it) }
      accessPrograms?.let { put("access_programs", it) }
      contextManagement?.let { put("context_management", it) }
      conversation?.let { put("conversation", it) }
      debug?.let { put("debug", it) }
      deferredTools?.let { put("deferred_tools", it) }
      imageConfig?.let { put("image_config", it) }
      models?.let { put("models", it) }
      plugins?.let { put("plugins", it) }
      prompt?.let { put("prompt", it) }
      route?.let { put("route", it) }
      stopServerToolsWhen?.let { put("stop_server_tools_when", it) }
    }.toString().encodeToByteArray()
}

/** Inclusive counts. Cache and reasoning details in [raw] are already counted. */
class ResponsesUsage internal constructor(val raw: JsonObject) {
  private fun count(key: String) = checkNotNull(raw[key].longValue?.takeIf { it >= 0 })

  val inputTokens: Long = count("input_tokens")
  val outputTokens: Long = count("output_tokens")
  val totalTokens: Long = count("total_tokens")

  init {
    check(inputTokens <= totalTokens && totalTokens - inputTokens == outputTokens)
  }
}

class ResponsesResponse internal constructor(val raw: JsonObject, val requestKeys: RequestKeys) {
  val id: String = checkNotNull(raw["id"].stringValue?.takeIf { it.startsWith("resp_") })
  val model: String = checkNotNull(raw["model"].stringValue)
  val aipay: AIPayReceipt = generationReceipt(raw["aipay"])
  val receiptOnly: Boolean = raw["type"].stringValue == "aipay_receipt"
  val status: String?
  val output: JsonArray?
  val usage: ResponsesUsage?

  init {
    if (receiptOnly) {
      check(aipay.replayed == true && raw["aipay"]["note"].stringValue != null)
      status = null
      output = null
      usage = null
    } else {
      check(raw["object"].stringValue == "response" && raw["store"].boolValue == false)
      status = checkNotNull(raw["status"].stringValue)
      check(status == "completed" || status == "incomplete")
      output = checkNotNull(raw["output"].arrayValue)
      usage = ResponsesUsage(checkNotNull(raw["usage"].objectValue))
    }
  }
}

/** Includes unknown additive response events. Only terminal events and replays carry a receipt. */
class ResponsesEvent internal constructor(val raw: JsonObject, val response: ResponsesResponse? = null) {
  val type: String = raw["type"].stringValue ?: "replay"
  val sequenceNumber: Int? = raw["sequence_number"].intValue
  val delta: String? = raw["delta"].stringValue
  val aipay: AIPayReceipt? get() = response?.aipay
}

private class ResponseFrames(private val keys: RequestKeys, private val model: String) {
  private var id: String? = null
  private var index = 0
  private var terminal: ResponsesEvent? = null

  fun decode(frame: String): ResponsesEvent? {
    if (frame == "[DONE]") return checkNotNull(terminal)
    val raw = checkNotNull(parseJson(frame).objectValue)
    val type = raw["type"].stringValue
    if (type == "error" || type == "response.failed" || raw["error"].objectValue != null) {
      throw errorFromEnvelope(200, raw, keys)
    }
    check(type != null && type.startsWith("response.") && terminal == null && raw["sequence_number"].intValue == index)
    val value = raw["response"]
    if (type == "response.created") {
      check(index == 0 && value["object"].stringValue == "response" && value["model"].stringValue == model)
      id = checkNotNull(value["id"].stringValue?.takeIf { it.startsWith("resp_") })
    } else {
      checkNotNull(id)
      if (type == "response.in_progress") {
        check(value["id"].stringValue == id && value["model"].stringValue == model)
      } else if (type == "response.completed" || type == "response.incomplete") {
        val result = ResponsesResponse(checkNotNull(value.objectValue), keys)
        check(result.id == id && result.model == model && type == "response." + result.status)
        terminal = ResponsesEvent(raw, result)
        return null
      }
    }
    index++
    return ResponsesEvent(raw)
  }
}

/** Collect once. The settled event is released after the end marker. */
class ResponsesStream internal constructor(
  val requestKeys: RequestKeys,
  private val model: String,
  private val response: AIPayHttpResponse?,
  private val replay: ResponsesResponse?,
) : Flow<ResponsesEvent>, Closeable {
  private val started = AtomicBoolean(false)

  private inline fun <T> checked(block: () -> T): T =
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (e: AIPayApiError) {
      throw e
    } catch (e: Exception) {
      throw StreamTruncatedError("Incomplete Responses stream. Keep the original payload and request keys.", requestKeys, e)
    }

  private val events: Flow<ResponsesEvent> = flow {
    check(started.compareAndSet(false, true)) { "Responses stream already collected or closed" }
    if (replay != null) {
      emit(ResponsesEvent(buildJsonObject { put("type", "replay"); put("response", replay.raw) }, replay))
      return@flow
    }
    val source = checkNotNull(response)
    val parser = SseDataFrameParser()
    val state = ResponseFrames(requestKeys, model)
    try {
      while (true) {
        val frames = checked { parser.feed(checkNotNull(source.read())) }
        for (frame in frames) {
          val event = checked { state.decode(frame) } ?: continue
          emit(event)
          if (event.response != null) return@flow
        }
      }
    } finally {
      source.close()
    }
  }

  override suspend fun collect(collector: FlowCollector<ResponsesEvent>) = events.collect(collector)

  override fun close() {
    started.set(true)
    response?.close()
  }
}

class AIPayResponsesClient internal constructor(private val core: ClientCore) {
  private suspend fun send(params: ResponsesParams, stream: Boolean): GenerationOutcome<ResponsesResponse> =
    core.sendGeneration(
      GenerationEndpoint.RESPONSES, params.body(stream), params.model, stream,
      params.idempotencyKey, params.replayKey, null, params.maxOutputTokens, ::ResponsesResponse,
    )

  suspend fun create(params: ResponsesParams): ResponsesResponse =
    when (val result = send(params, stream = false)) {
      is GenerationOutcome.Complete -> result.value
      is GenerationOutcome.Events -> {
        result.response.close()
        throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, result.response.status, UnexpectedEventStream(), result.keys)
      }
    }

  suspend fun stream(params: ResponsesParams): ResponsesStream =
    when (val result = send(params, stream = true)) {
      is GenerationOutcome.Complete -> ResponsesStream(result.value.requestKeys, params.model, null, result.value)
      is GenerationOutcome.Events -> ResponsesStream(result.keys, params.model, result.response, null)
    }
}
