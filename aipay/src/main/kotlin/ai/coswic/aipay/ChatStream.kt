package ai.coswic.aipay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The events of one streaming chat request, in order (see [ChatStreamEvent]). Collect it once.
 *
 * - The financial final state is the [ChatStreamEvent.Receipt] event (or [ChatStreamEvent.Replay]). `[DONE]`
 *   alone is only a transport marker: when the server cannot tell the outcome it sends a `usage_unknown`
 *   error frame and then `[DONE]`.
 * - An error frame (`{"error": {...}}`) throws the matching [AIPayApiError] (charged and outcome are in its
 *   details).
 * - A stream that ends or fails before its receipt throws [StreamTruncatedError]: the outcome is unknown and
 *   the request may have been charged. Resend the same payload with [requestKeys] to learn the result; never
 *   start over with new keys. Cancelling the collector cancels the request the same way: keep [requestKeys].
 * - Once the receipt is in hand the charge is booked: a disconnect after it ends the stream normally, and
 *   frames after it are ignored.
 *
 * Every error carries [requestKeys]. [close] may be called from any thread, the main thread included.
 */
class ChatStream internal constructor(
  /** The keys this request was sent with. */
  val requestKeys: RequestKeys,
  private val response: AIPayHttpResponse?,
  /** A same-key resend of an already-settled streaming request returns one-off JSON instead of SSE. */
  private val replay: ChatCompletion?,
) : Flow<ChatStreamEvent>, Closeable {
  private val started = AtomicBoolean(false)
  private val closed = AtomicBoolean(false)

  // Collected through a `flow {}` builder, which checks the collector's context. (Not AbstractFlow: it still
  // needs an experimental opt-in, which a public SDK should not pass on.)
  private val events: Flow<ChatStreamEvent> = flow { run(this) }

  override suspend fun collect(collector: FlowCollector<ChatStreamEvent>) = events.collect(collector)

  /**
   * Stops reading and releases the connection (needed only when the stream is not collected to the end). Returns
   * at once, from any thread.
   */
  override fun close() {
    closed.set(true)
    started.set(true)
    response?.close()
  }

  private suspend fun run(collector: FlowCollector<ChatStreamEvent>) {
    check(started.compareAndSet(false, true)) {
      if (closed.get()) "the ChatStream was closed" else "a ChatStream can be collected only once"
    }
    if (replay != null) {
      collector.emit(ChatStreamEvent.Replay(replay))
      return
    }
    val response = checkNotNull(response)
    try {
      val parser = SseDataFrameParser()
      var sawReceipt = false
      while (true) {
        val chunk =
          try {
            response.read()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            if (sawReceipt) return
            throw transportFailed(e)
          }
        if (chunk == null) {
          if (sawReceipt) return
          throw ended()
        }
        val frames =
          try {
            parser.feed(chunk)
          } catch (e: SseDataFrameParser.EventTooLarge) {
            if (sawReceipt) return
            throw transportFailed(e)
          }
        for (frame in frames) {
          if (sawReceipt) {
            // The receipt is the financial final state; nothing after it changes the outcome.
            if (frame == "[DONE]") return
            continue
          }
          // A transport marker, not a financial final state.
          if (frame == "[DONE]") throw ended()
          val json =
            parseJson(frame) as? JsonObject
              ?: throw StreamTruncatedError("malformed SSE frame (protocol corruption)", requestKeys)
          // An error frame, when `error` is truthy as the TypeScript SDK reads it.
          if (isTruthy(json["error"])) throw errorFromEnvelope(200, json, requestKeys)
          val usage = json["usage"] as? JsonObject
          val aipay = json["aipay"] as? JsonObject
          if (usage != null && aipay != null) {
            // The receipt frame: settlement is committed, the outcome is known.
            sawReceipt = true
            val finishReason = json["choices"].arrayValue?.firstOrNull()["finish_reason"].stringValue
            collector.emit(ChatStreamEvent.Receipt(ChatUsage.fromJson(usage, json["created"].longValue), AIPayReceipt.fromJson(aipay), finishReason))
            continue
          }
          for (event in chunkEvents(ChatChunk.fromJson(json))) collector.emit(event)
        }
      }
    } finally {
      response.close()
    }
  }

  private fun isTruthy(value: JsonElement?): Boolean =
    when (value) {
      null, JsonNull -> false
      is JsonObject, is JsonArray -> true
      is JsonPrimitive ->
        if (value.isString) {
          value.content.isNotEmpty()
        } else {
          value.content != "false" && value.content.toDoubleOrNull()?.let { it != 0.0 && !it.isNaN() } != false
        }
    }

  private fun ended(): StreamTruncatedError =
    StreamTruncatedError(
      "stream ended before receipt/[DONE]; outcome unknown — retry with the same keys to learn the result",
      requestKeys,
    )

  private fun transportFailed(cause: Throwable): StreamTruncatedError =
    StreamTruncatedError(
      "stream transport failed before receipt/[DONE]; outcome unknown — retry with the same keys to learn the result ($cause)",
      requestKeys,
      cause,
    )

  private fun chunkEvents(chunk: ChatChunk): List<ChatStreamEvent> {
    val choice = chunk.choices.firstOrNull() ?: return emptyList()
    val delta = choice.delta
    val events = ArrayList<ChatStreamEvent>(2)
    val reasoning = delta.reasoning?.takeIf { it.isNotEmpty() }
    val details = delta.reasoningDetails?.takeIf { it.isNotEmpty() }
    if (reasoning != null || details != null) events.add(ChatStreamEvent.Reasoning(reasoning, details, chunk))
    delta.audio?.let { events.add(ChatStreamEvent.Audio(it, chunk)) }
    delta.annotations?.takeIf { it.isNotEmpty() }?.let { events.add(ChatStreamEvent.Annotations(it, chunk)) }
    delta.toolCalls?.takeIf { it.isNotEmpty() }?.let { events.add(ChatStreamEvent.ToolCalls(it, chunk)) }
    delta.refusal?.takeIf { it.isNotEmpty() }?.let { events.add(ChatStreamEvent.Refusal(it, chunk)) }
    delta.content?.takeIf { it.isNotEmpty() }?.let { events.add(ChatStreamEvent.Delta(it, chunk)) }
    choice.logprobs?.let { events.add(ChatStreamEvent.Logprobs(it, chunk)) }
    return events
  }
}
