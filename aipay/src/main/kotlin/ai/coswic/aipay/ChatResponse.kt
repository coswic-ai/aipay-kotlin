package ai.coswic.aipay

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Token counts. [raw] keeps every field the server sent. */
data class ChatUsage(
  val promptTokens: Int,
  val completionTokens: Int,
  val totalTokens: Int,
  val raw: JsonElement,
) {
  internal companion object {
    fun fromJson(json: JsonElement?): ChatUsage {
      val value = json ?: JsonObject(emptyMap())
      return ChatUsage(
        value["prompt_tokens"].intValue ?: 0,
        value["completion_tokens"].intValue ?: 0,
        value["total_tokens"].intValue ?: 0,
        value,
      )
    }
  }
}

/** The log probability of one output token and its most likely alternatives. */
data class ChatTokenLogprob(
  val token: String,
  val logprob: Double,
  val bytes: List<Int>?,
  val topLogprobs: List<Alternative>,
) {
  data class Alternative(val token: String, val logprob: Double, val bytes: List<Int>?)

  internal companion object {
    private fun bytesOf(json: JsonElement?): List<Int>? = json.arrayValue?.mapNotNull { it.intValue }

    fun fromJson(json: JsonElement): ChatTokenLogprob? {
      val token = json["token"].stringValue ?: return null
      val logprob = json["logprob"].doubleValue ?: return null
      val alternatives =
        (json["top_logprobs"].arrayValue ?: emptyList()).mapNotNull { item ->
          val altToken = item["token"].stringValue ?: return@mapNotNull null
          val altLogprob = item["logprob"].doubleValue ?: return@mapNotNull null
          Alternative(altToken, altLogprob, bytesOf(item["bytes"]))
        }
      return ChatTokenLogprob(token, logprob, bytesOf(json["bytes"]), alternatives)
    }
  }
}

/** Log probabilities of one choice (`logprobs = true`). */
data class ChatLogprobs(val content: List<ChatTokenLogprob>?, val refusal: List<ChatTokenLogprob>?) {
  internal companion object {
    fun fromJson(json: JsonElement?): ChatLogprobs? {
      if (json !is JsonObject) return null
      return ChatLogprobs(
        json["content"].arrayValue?.mapNotNull(ChatTokenLogprob::fromJson),
        json["refusal"].arrayValue?.mapNotNull(ChatTokenLogprob::fromJson),
      )
    }
  }
}

/** Spoken output of a non-streaming reply (base64 audio and its transcript). */
data class ChatAudioReplay(val data: String, val transcript: String)

/** The assistant's message in a non-streaming reply. */
data class ChatResponseMessage(
  val role: String,
  val content: String?,
  val toolCalls: List<ChatToolCall>?,
  val refusal: String?,
  val reasoning: String?,
  val reasoningDetails: List<ChatReasoningDetail>?,
  val audio: ChatAudioReplay?,
  val raw: JsonElement,
) {
  internal companion object {
    fun fromJson(json: JsonElement?): ChatResponseMessage {
      val value = json ?: JsonObject(emptyMap())
      val audioData = value["audio"]["data"].stringValue
      return ChatResponseMessage(
        role = value["role"].stringValue ?: "assistant",
        content = value["content"].stringValue,
        toolCalls = value["tool_calls"].arrayValue?.mapNotNull(ChatToolCall::fromJson),
        refusal = value["refusal"].stringValue,
        reasoning = value["reasoning"].stringValue,
        reasoningDetails = value["reasoning_details"].arrayValue?.map(::ChatReasoningDetail),
        audio = audioData?.let { ChatAudioReplay(it, value["audio"]["transcript"].stringValue ?: "") },
        raw = value,
      )
    }
  }
}

/** A non-streaming reply. [aipay] is the receipt: what the user was charged for this request. */
data class ChatCompletion(
  val id: String,
  val objectType: String,
  val model: String,
  val choices: List<Choice>,
  val usage: ChatUsage,
  val aipay: AIPayReceipt,
  val raw: JsonElement,
) {
  data class Choice(
    val index: Int,
    val message: ChatResponseMessage,
    val logprobs: ChatLogprobs?,
    val finishReason: String?,
  )

  internal class MissingReceipt : Exception("chat response has no aipay receipt")

  internal companion object {
    fun fromJson(json: JsonElement): ChatCompletion {
      val receipt = json["aipay"] as? JsonObject ?: throw MissingReceipt()
      val choices =
        (json["choices"].arrayValue ?: emptyList()).mapIndexed { offset, choice ->
          Choice(
            choice["index"].intValue ?: offset,
            ChatResponseMessage.fromJson(choice["message"]),
            ChatLogprobs.fromJson(choice["logprobs"]),
            choice["finish_reason"].stringValue,
          )
        }
      return ChatCompletion(
        id = json["id"].stringValue ?: "",
        objectType = json["object"].stringValue ?: "",
        model = json["model"].stringValue ?: "",
        choices = choices,
        usage = ChatUsage.fromJson(json["usage"]),
        aipay = AIPayReceipt.fromJson(receipt),
        raw = json,
      )
    }
  }
}

/** Part of the spoken output of a stream. */
data class ChatAudioDelta(val data: String?, val transcript: String?)

/** Part of a tool call in a stream; join the parts of one [index] in order. */
data class ChatToolCallDelta(
  val index: Int,
  val id: String?,
  val type: String?,
  val functionName: String?,
  val arguments: String?,
)

/** One `chat.completion.chunk` frame of a stream. */
data class ChatChunk(
  val id: String,
  val objectType: String,
  val model: String,
  val choices: List<Choice>,
  val raw: JsonElement,
) {
  data class Delta(
    val role: String?,
    val content: String?,
    val audio: ChatAudioDelta?,
    val toolCalls: List<ChatToolCallDelta>?,
    val refusal: String?,
    val reasoning: String?,
    val reasoningDetails: List<ChatReasoningDetail>?,
  )

  data class Choice(val index: Int, val delta: Delta, val logprobs: ChatLogprobs?, val finishReason: String?)

  internal companion object {
    fun fromJson(json: JsonElement): ChatChunk {
      val choices =
        (json["choices"].arrayValue ?: emptyList()).mapIndexed { offset, choice ->
          val delta = choice["delta"] ?: JsonObject(emptyMap())
          val audioJson = delta["audio"] as? JsonObject
          val audio =
            audioJson?.let {
              val data = it["data"].stringValue
              val transcript = it["transcript"].stringValue
              if (data != null || transcript != null) ChatAudioDelta(data, transcript) else null
            }
          Choice(
            index = choice["index"].intValue ?: offset,
            delta =
              Delta(
                role = delta["role"].stringValue,
                content = delta["content"].stringValue,
                audio = audio,
                toolCalls =
                  delta["tool_calls"].arrayValue?.mapIndexed { position, call ->
                    ChatToolCallDelta(
                      index = call["index"].intValue ?: position,
                      id = call["id"].stringValue,
                      type = call["type"].stringValue,
                      functionName = call["function"]["name"].stringValue,
                      arguments = call["function"]["arguments"].stringValue,
                    )
                  },
                refusal = delta["refusal"].stringValue,
                reasoning = delta["reasoning"].stringValue,
                reasoningDetails = delta["reasoning_details"].arrayValue?.map(::ChatReasoningDetail),
              ),
            logprobs = ChatLogprobs.fromJson(choice["logprobs"]),
            finishReason = choice["finish_reason"].stringValue,
          )
        }
      return ChatChunk(
        id = json["id"].stringValue ?: "",
        objectType = json["object"].stringValue ?: "",
        model = json["model"].stringValue ?: "",
        choices = choices,
        raw = json,
      )
    }
  }
}

/**
 * The events of a streaming chat request. Within one frame they come in this order: reasoning, audio, tool
 * calls, refusal, text, log probabilities. [Receipt] is the financial final state; [Replay] replaces the
 * whole stream when a same-key resend found the request already settled.
 */
sealed class ChatStreamEvent {
  /** Text of the answer. */
  data class Delta(val text: String, val chunk: ChatChunk) : ChatStreamEvent()

  data class Audio(val audio: ChatAudioDelta, val chunk: ChatChunk) : ChatStreamEvent()

  data class ToolCalls(val toolCalls: List<ChatToolCallDelta>, val chunk: ChatChunk) : ChatStreamEvent()

  data class Refusal(val text: String, val chunk: ChatChunk) : ChatStreamEvent()

  data class Reasoning(val text: String?, val details: List<ChatReasoningDetail>?, val chunk: ChatChunk) : ChatStreamEvent()

  data class Logprobs(val logprobs: ChatLogprobs, val chunk: ChatChunk) : ChatStreamEvent()

  /** The receipt frame: settlement is committed and the outcome is known. */
  data class Receipt(val usage: ChatUsage, val aipay: AIPayReceipt, val finishReason: String?) : ChatStreamEvent()

  /** A same-key resend of an already-settled streaming request returned the stored reply as one JSON. */
  data class Replay(val completion: ChatCompletion) : ChatStreamEvent()
}
