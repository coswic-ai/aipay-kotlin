package ai.coswic.aipay

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Who wrote a message. */
enum class ChatRole(val wire: String) {
  SYSTEM("system"),
  USER("user"),
  ASSISTANT("assistant"),
  TOOL("tool"),
}

/** One part of a multi-part user message. Send only the kinds the model's `capabilities.inputs` lists. */
sealed class ChatContentPart {
  data class Text(val text: String) : ChatContentPart()

  /**
   * An inline image: [url] must be a `data:image/...;base64,...` URL (https image URLs are refused before
   * any hold; the gateway never fetches user-supplied URLs). [detail] (`auto`, `low`, `high`) is sent as
   * given. Which models accept images, and their limits, come from `models.list()`.
   */
  data class ImageUrl(val url: String, val detail: String? = null) : ChatContentPart() {
    override fun toString(): String = "ImageUrl(${url.length} characters, detail=$detail)"
  }

  /**
   * One inline audio clip, base64 without a `data:` prefix; [format] such as `wav` or `mp3` (a model's
   * accepted formats are in its catalog row).
   */
  data class InputAudio(val data: String, val format: String) : ChatContentPart() {
    override fun toString(): String = "InputAudio(format=$format, ${data.length} base64 characters)"
  }

  /** A PDF as `data:application/pdf;base64,...`, only on models whose catalog row offers native PDF input. */
  data class File(val fileData: String, val filename: String? = null) : ChatContentPart() {
    override fun toString(): String = "File(filename=$filename, ${fileData.length} characters)"
  }

  internal fun toJson(): JsonObject =
    when (this) {
      is Text -> buildJsonObject {
        put("type", "text")
        put("text", text)
      }
      is ImageUrl -> buildJsonObject {
        put("type", "image_url")
        put(
          "image_url",
          buildJsonObject {
            put("url", url)
            detail?.let { put("detail", it) }
          },
        )
      }
      is InputAudio -> buildJsonObject {
        put("type", "input_audio")
        put(
          "input_audio",
          buildJsonObject {
            put("data", data)
            put("format", format)
          },
        )
      }
      is File -> buildJsonObject {
        put("type", "file")
        put(
          "file",
          buildJsonObject {
            filename?.let { put("filename", it) }
            put("file_data", fileData)
          },
        )
      }
    }
}

/** A function the model may call; needs a model that declares `tools` (see `aipay.capabilities`). */
data class ChatTool(val function: Function) {
  val type: String get() = "function"

  data class Function(
    val name: String,
    val description: String? = null,
    /** The JSON Schema of the arguments. */
    val parameters: JsonElement? = null,
    val strict: Boolean? = null,
  )

  internal fun toJson(): JsonObject = buildJsonObject {
    put("type", type)
    put(
      "function",
      buildJsonObject {
        put("name", function.name)
        function.description?.let { put("description", it) }
        function.parameters?.let { put("parameters", it) }
        function.strict?.let { put("strict", it) }
      },
    )
  }

  companion object {
    fun function(name: String, description: String? = null, parameters: JsonElement? = null, strict: Boolean? = null): ChatTool =
      ChatTool(Function(name, description, parameters, strict))
  }
}

/** A tool call the model made; send it back in assistant history with the tool's answer. */
data class ChatToolCall(val id: String, val function: Function, val type: String = "function") {
  data class Function(val name: String, val arguments: String)

  internal fun toJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("type", type)
    put(
      "function",
      buildJsonObject {
        put("name", function.name)
        put("arguments", function.arguments)
      },
    )
  }

  internal companion object {
    fun fromJson(json: JsonElement): ChatToolCall? {
      val id = json["id"].stringValue ?: return null
      val name = json["function"]["name"].stringValue ?: return null
      return ChatToolCall(id, Function(name, json["function"]["arguments"].stringValue ?: ""), json["type"].stringValue ?: "function")
    }
  }
}

/** Which tool the model must call. */
sealed class ChatToolChoice {
  object None : ChatToolChoice()

  object Auto : ChatToolChoice()

  object Required : ChatToolChoice()

  data class Function(val name: String) : ChatToolChoice()

  internal fun toJson(): JsonElement =
    when (this) {
      None -> JsonPrimitive("none")
      Auto -> JsonPrimitive("auto")
      Required -> JsonPrimitive("required")
      is Function -> buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject { put("name", name) })
      }
    }
}

/** Structured output. */
sealed class ChatResponseFormat {
  object Text : ChatResponseFormat()

  /** Any JSON object (`json_object`). */
  object JsonMode : ChatResponseFormat()

  /** JSON matching [schema] (`json_schema`). */
  data class JsonSchema(
    val name: String,
    val description: String? = null,
    val schema: JsonElement? = null,
    val strict: Boolean? = null,
  ) : ChatResponseFormat()

  internal fun toJson(): JsonObject =
    when (this) {
      Text -> buildJsonObject { put("type", "text") }
      JsonMode -> buildJsonObject { put("type", "json_object") }
      is JsonSchema -> buildJsonObject {
        put("type", "json_schema")
        put(
          "json_schema",
          buildJsonObject {
            put("name", name)
            description?.let { put("description", it) }
            schema?.let { put("schema", it) }
            strict?.let { put("strict", it) }
          },
        )
      }
    }
}

/** One stop sequence or several. */
sealed class ChatStop {
  data class Single(val value: String) : ChatStop()

  data class Multiple(val values: List<String>) : ChatStop()

  internal fun toJson(): JsonElement =
    when (this) {
      is Single -> JsonPrimitive(value)
      is Multiple -> JsonArray(values.map(::JsonPrimitive))
    }

  companion object {
    fun of(value: String): ChatStop = Single(value)

    fun of(vararg values: String): ChatStop = Multiple(values.toList())
  }
}

/** Spoken output (with `modalities = listOf("text", "audio")`, streaming only). */
data class ChatAudioOutputParams(val voice: String, val format: String) {
  internal fun toJson(): JsonObject = buildJsonObject {
    put("voice", voice)
    put("format", format)
  }
}

/** One reasoning detail, kept verbatim so it can be sent back in assistant history. */
data class ChatReasoningDetail(val raw: JsonElement) {
  val type: String? get() = raw["type"].stringValue
  val text: String? get() = raw["text"].stringValue
  val summary: String? get() = raw["summary"].stringValue
}

/**
 * A conversation message.
 *
 * `assistant` history may carry [toolCalls] (with [content] [Content.Null] or null) and the reasoning the
 * model returned; only those assistant messages may omit content. A `tool` message answers one call through
 * [toolCallId] and must include string content.
 */
data class ChatMessage(
  val role: ChatRole,
  /** null leaves `content` out of the request. */
  val content: Content?,
  val toolCalls: List<ChatToolCall>? = null,
  val toolCallId: String? = null,
  val reasoning: String? = null,
  /** Alias of [reasoning] in assistant history. Send only one of the two. */
  val reasoningContent: String? = null,
  val reasoningDetails: List<ChatReasoningDetail>? = null,
) {
  sealed class Content {
    data class Text(val text: String) : Content()

    data class Parts(val parts: List<ChatContentPart>) : Content()

    /** An explicit JSON `null` (assistant tool-call history). */
    object Null : Content()
  }

  internal fun toJson(): JsonObject = buildJsonObject {
    put("role", role.wire)
    when (val content = content) {
      is Content.Text -> put("content", content.text)
      is Content.Parts -> put("content", JsonArray(content.parts.map { it.toJson() }))
      Content.Null -> put("content", JsonNull)
      null -> {}
    }
    toolCalls?.let { calls -> put("tool_calls", JsonArray(calls.map { it.toJson() })) }
    toolCallId?.let { put("tool_call_id", it) }
    reasoning?.let { put("reasoning", it) }
    reasoningContent?.let { put("reasoning_content", it) }
    reasoningDetails?.let { details -> put("reasoning_details", JsonArray(details.map { it.raw })) }
  }

  companion object {
    fun system(text: String): ChatMessage = ChatMessage(ChatRole.SYSTEM, Content.Text(text))

    fun user(text: String): ChatMessage = ChatMessage(ChatRole.USER, Content.Text(text))

    fun user(parts: List<ChatContentPart>): ChatMessage = ChatMessage(ChatRole.USER, Content.Parts(parts))

    fun assistant(text: String): ChatMessage = ChatMessage(ChatRole.ASSISTANT, Content.Text(text))

    /** The answer to one tool call. */
    fun tool(callId: String, content: String): ChatMessage =
      ChatMessage(ChatRole.TOOL, Content.Text(content), toolCallId = callId)

    /**
     * The assistant's reply as history for the next turn: its content (left out when it had none), tool
     * calls and reasoning, unchanged.
     */
    fun assistantReply(message: ChatResponseMessage): ChatMessage =
      ChatMessage(
        ChatRole.ASSISTANT,
        message.content?.let { Content.Text(it) },
        toolCalls = message.toolCalls,
        reasoning = message.reasoning,
        reasoningDetails = message.reasoningDetails,
      )
  }
}

/**
 * A chat request: the OpenAI-compatible fields AI Pay accepts.
 *
 * Every field you set is sent verbatim and the server validates it; nothing you did not set is sent.
 * Sampling parameters, `tools`, `responseFormat`, `logprobs` and `modalities` are each admitted only on
 * models that support them (400 `model_parameter_unsupported` / `modality_unsupported` otherwise, before any
 * hold). Pick models from `models.list()` (`aipay.capabilities`) rather than hard-coding.
 */
data class ChatParams(
  /** The exact id from `models.list()` (sent unchanged). */
  val model: String,
  val messages: List<ChatMessage>,
  val maxTokens: Int? = null,
  val temperature: Double? = null,
  val topP: Double? = null,
  val topK: Int? = null,
  val minP: Double? = null,
  val topA: Double? = null,
  val frequencyPenalty: Double? = null,
  val presencePenalty: Double? = null,
  val repetitionPenalty: Double? = null,
  val seed: Long? = null,
  val stop: ChatStop? = null,
  val logitBias: Map<String, Double>? = null,
  val responseFormat: ChatResponseFormat? = null,
  val structuredOutputs: Boolean? = null,
  val tools: List<ChatTool>? = null,
  val toolChoice: ChatToolChoice? = null,
  val parallelToolCalls: Boolean? = null,
  /** Token log probabilities (`topLogprobs` 0–20 needs `logprobs = true`). */
  val logprobs: Boolean? = null,
  val topLogprobs: Int? = null,
  /** Output modalities, always including `"text"`. `listOf("text", "audio")` needs [audio] and streaming. */
  val modalities: List<String>? = null,
  val audio: ChatAudioOutputParams? = null,
  /**
   * Overrides the generated Idempotency-Key. To learn the outcome of a request whose response was lost,
   * resend the same payload with the original key.
   */
  val idempotencyKey: String? = null,
  /** Overrides the generated Replay-Key; keep it as a pair with [idempotencyKey]. */
  val replayKey: String? = null,
) {
  // The Replay-Key decrypts the stored response: never print it.
  override fun toString(): String =
    "ChatParams(model=$model, messages=${messages.size}, maxTokens=$maxTokens, idempotencyKey=$idempotencyKey, " +
      "replayKey=${if (replayKey == null) "null" else "<redacted>"})"

  /** The same request with keys of your own, so you can recover it even if you cancel it. */
  fun withNewKeys(replayKey: Boolean = false): ChatParams =
    copy(idempotencyKey = AIPayCrypto.randomUuid(), replayKey = if (replayKey) generateReplayKey() else null)
}

/** The JSON body of POST /v1/chat/completions. */
internal fun chatRequestBody(params: ChatParams, maxTokens: Int?, stream: Boolean): ByteArray {
  val body = buildJsonObject {
    put("model", params.model)
    put("messages", JsonArray(params.messages.map { it.toJson() }))
    maxTokens?.let { put("max_tokens", it) }
    params.temperature?.let { put("temperature", it) }
    params.topP?.let { put("top_p", it) }
    params.topK?.let { put("top_k", it) }
    params.minP?.let { put("min_p", it) }
    params.topA?.let { put("top_a", it) }
    params.frequencyPenalty?.let { put("frequency_penalty", it) }
    params.presencePenalty?.let { put("presence_penalty", it) }
    params.repetitionPenalty?.let { put("repetition_penalty", it) }
    params.seed?.let { put("seed", it) }
    params.stop?.let { put("stop", it.toJson()) }
    params.logitBias?.let { bias -> put("logit_bias", JsonObject(bias.mapValues { JsonPrimitive(it.value) })) }
    params.responseFormat?.let { put("response_format", it.toJson()) }
    params.structuredOutputs?.let { put("structured_outputs", it) }
    params.tools?.let { tools -> put("tools", JsonArray(tools.map { it.toJson() })) }
    params.toolChoice?.let { put("tool_choice", it.toJson()) }
    params.parallelToolCalls?.let { put("parallel_tool_calls", it) }
    params.logprobs?.let { put("logprobs", it) }
    params.topLogprobs?.let { put("top_logprobs", it) }
    params.modalities?.let { modalities -> put("modalities", JsonArray(modalities.map(::JsonPrimitive))) }
    params.audio?.let { put("audio", it.toJson()) }
    if (stream) put("stream", true)
  }
  return body.toString().toByteArray(Charsets.UTF_8)
}
