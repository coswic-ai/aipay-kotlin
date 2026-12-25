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

/** Anthropic Messages. Typed JSON blocks keep citations, signed thinking and tool results intact. */
class MessagesParams(
  val model: String,
  val messages: List<JsonObject>,
  val maxTokens: Int,
  val system: JsonElement? = null,
  val cacheControl: JsonObject? = null,
  val thinking: JsonObject? = null,
  val tools: List<JsonObject>? = null,
  val toolChoice: JsonObject? = null,
  val temperature: Double? = null,
  val topP: Double? = null,
  val topK: Int? = null,
  val stopSequences: List<String>? = null,
  val outputConfig: JsonObject? = null,
  val metadata: JsonObject? = null,
  val idempotencyKey: String? = null,
  val replayKey: String? = null,
  val provider: ProviderPrivacy? = null,
) {
  internal fun body(stream: Boolean): ByteArray =
    buildJsonObject {
      put("model", model)
      put("messages", JsonArray(messages))
      put("max_tokens", maxTokens)
      put("stream", stream)
      system?.let { put("system", it) }
      cacheControl?.let { put("cache_control", it) }
      thinking?.let { put("thinking", it) }
      tools?.let { put("tools", JsonArray(it)) }
      toolChoice?.let { put("tool_choice", it) }
      temperature?.let { put("temperature", it) }
      topP?.let { put("top_p", it) }
      topK?.let { put("top_k", it) }
      stopSequences?.let { put("stop_sequences", JsonArray(it.map(::JsonPrimitive))) }
      outputConfig?.let { put("output_config", it) }
      metadata?.let { put("metadata", it) }
      provider?.let { put("provider", it.toJson()) }
    }.toString().encodeToByteArray()
}

/** Ordinary input excludes reads and writes. Output includes thinking. */
class MessagesUsage internal constructor(val raw: JsonObject) {
  private fun count(key: String) = checkNotNull(raw[key].longValue?.takeIf { it >= 0 })

  val inputTokens: Long = count("input_tokens")
  val outputTokens: Long = count("output_tokens")
  val cacheCreationInputTokens: Long = count("cache_creation_input_tokens")
  val cacheReadInputTokens: Long = count("cache_read_input_tokens")
}

internal fun generationReceipt(raw: JsonElement?): AIPayReceipt =
  AIPayReceipt.fromJson(checkNotNull(raw.objectValue)).also {
    check(!it.usageEventId.isNullOrEmpty() && isDigits(it.costUUsd.orEmpty()))
    check(!it.requestId.isNullOrEmpty() && it.currency == "USD")
  }

class MessagesResponse internal constructor(val raw: JsonObject, val requestKeys: RequestKeys) {
  val id: String = checkNotNull(raw["id"].stringValue)
  val model: String = checkNotNull(raw["model"].stringValue)
  val aipay: AIPayReceipt = generationReceipt(raw["aipay"])
  val receiptOnly: Boolean = raw["type"].stringValue == "aipay_receipt"
  val content: JsonArray?
  val stopReason: String?
  val usage: MessagesUsage?

  init {
    if (receiptOnly) {
      check(raw["aipay"]["replayed"].boolValue == true && raw["aipay"]["note"].stringValue != null)
      content = null
      stopReason = null
      usage = null
    } else {
      check(raw["type"].stringValue == "message" && raw["role"].stringValue == "assistant")
      content = checkNotNull(raw["content"].arrayValue)
      stopReason = checkNotNull(raw["stop_reason"].stringValue)
      usage = MessagesUsage(checkNotNull(raw["usage"].objectValue))
    }
  }
}

/** One native event or a single JSON replay. Keep [raw] for complete block data. */
class MessagesEvent internal constructor(val raw: JsonObject, val replay: MessagesResponse? = null) {
  val type: String = if (replay != null) "replay" else checkNotNull(raw["type"].stringValue)
  val index: Int? = raw["index"].intValue
  val delta: JsonObject? = raw["delta"].objectValue
  val contentBlock: JsonObject? = raw["content_block"].objectValue
  val aipay: AIPayReceipt? = if (type == "message_delta") generationReceipt(raw["aipay"]) else replay?.aipay
  val usage: MessagesUsage? =
    when (type) {
      "message_start" -> MessagesUsage(checkNotNull(raw["message"]["usage"].objectValue))
      "message_delta" -> MessagesUsage(checkNotNull(raw["usage"].objectValue))
      else -> replay?.usage
    }
}

private class MessageFrames(private val keys: RequestKeys) {
  private var index = 0
  private var started = false
  private var active = false
  private var priced = false

  fun decode(frame: String): MessagesEvent? {
    val raw = checkNotNull(parseJson(frame).objectValue)
    if (raw["type"].stringValue == "error" || raw.containsKey("error")) throw errorFromEnvelope(200, raw, keys)
    when (checkNotNull(raw["type"].stringValue?.takeIf { it.isNotEmpty() })) {
      "message_start", "message_delta", "message_stop", "content_block_start", "content_block_delta", "content_block_stop" -> Unit
      else -> return null
    }
    val event = MessagesEvent(raw)
    when (event.type) {
      "message_start" -> {
        check(!started && raw["message"]["type"].stringValue == "message")
        started = true
      }
      "message_stop" -> check(priced)
      "message_delta" -> {
        check(started && !active && !priced && event.delta["stop_reason"].stringValue != null)
        priced = true
      }
      else -> {
        check(started && !priced && index == event.index)
        when (event.type) {
          "content_block_start" -> {
            check(!active && event.contentBlock != null)
            active = true
          }
          "content_block_delta" -> check(active && event.delta != null)
          "content_block_stop" -> {
            check(active)
            index++
            active = false
          }
          else -> error("Unexpected Messages event")
        }
      }
    }
    return event
  }
}

/** Collect once. A priced delta must be followed by message_stop. A JSON replay emits one event. */
class MessagesStream internal constructor(
  val requestKeys: RequestKeys,
  private val response: AIPayHttpResponse?,
  private val replay: MessagesResponse?,
) : Flow<MessagesEvent>, Closeable {
  private val started = AtomicBoolean(false)

  private inline fun <T> checked(block: () -> T): T =
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (e: AIPayApiError) {
      throw e
    } catch (e: Exception) {
      throw StreamTruncatedError("Incomplete Messages stream. Keep the original payload and request keys.", requestKeys, e)
    }

  private val events: Flow<MessagesEvent> = flow {
    check(started.compareAndSet(false, true)) { "Messages stream already collected or closed" }
    if (replay != null) {
      emit(MessagesEvent(replay.raw, replay))
      return@flow
    }
    val source = checkNotNull(response)
    val parser = SseDataFrameParser()
    val state = MessageFrames(requestKeys)
    try {
      while (true) {
        val frames = checked { parser.feed(checkNotNull(source.read())) }
        for (frame in frames) {
          val event = checked { state.decode(frame) } ?: continue
          // Collector errors and early cancellation must propagate unmodified.
          emit(event)
          if (event.type == "message_stop") return@flow
        }
      }
    } finally {
      source.close()
    }
  }

  override suspend fun collect(collector: FlowCollector<MessagesEvent>) = events.collect(collector)

  override fun close() {
    started.set(true)
    response?.close()
  }
}

internal sealed class GenerationOutcome<out T> {
  class Complete<T>(val value: T) : GenerationOutcome<T>()
  class Events(val response: AIPayHttpResponse, val keys: RequestKeys) : GenerationOutcome<Nothing>()
}

internal enum class GenerationEndpoint(val path: String) {
  MESSAGES("/v1/messages"),
  RESPONSES("/v1/responses"),
}

class AIPayMessagesClient internal constructor(private val core: ClientCore) {
  suspend fun create(params: MessagesParams): MessagesResponse =
    when (val result = core.sendMessages(params, stream = false)) {
      is GenerationOutcome.Complete -> result.value
      is GenerationOutcome.Events -> {
        result.response.close()
        throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, result.response.status, UnexpectedEventStream(), result.keys)
      }
    }

  suspend fun stream(params: MessagesParams): MessagesStream =
    when (val result = core.sendMessages(params, stream = true)) {
      is GenerationOutcome.Complete -> MessagesStream(result.value.requestKeys, null, result.value)
      is GenerationOutcome.Events -> MessagesStream(result.keys, result.response, null)
    }
}
