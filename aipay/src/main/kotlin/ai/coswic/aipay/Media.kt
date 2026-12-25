package ai.coswic.aipay

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.encoding.Base64

/** A single file. Byte input is snapshotted, then encoded on the worker when sending. */
class TranscriptionAudio private constructor(
  private val encoded: String?,
  private val bytes: ByteArray?,
  val format: String,
) {
  constructor(data: String, format: String) : this(data, null, format)
  constructor(bytes: ByteArray, format: String) : this(null, bytes.also {
    require(it.size in 1..18_000_000) { "Audio must be between 1 and 18,000,000 bytes" }
  }.copyOf(), format)

  /** Explicit access materializes the full base64 string. Sending bytes does not require it. */
  val data: String get() = encoded ?: Base64.encode(checkNotNull(bytes))

  internal fun requestBytes(payload: JsonObject): ByteArray {
    val length = if (bytes != null) {
      (bytes.size + 2) / 3 * 4
    } else {
      val text = checkNotNull(encoded)
      require(validBase64(text, 24_000_000)) { "Expected base64 audio up to 18,000,000 decoded bytes" }
      text.length
    }
    // Encode all caller-supplied strings with the JSON library. Both objects are nonempty
    // (model, format). Only base64 ASCII is written directly into the final request buffer.
    val outer = JsonObject(payload - "input_audio").toString()
    val audio = checkNotNull(payload["input_audio"].objectValue).toString()
    val prefix = (outer.dropLast(1) + ",\"input_audio\":" + audio.dropLast(1) + ",\"data\":\"").encodeToByteArray()
    val suffix = "\"}}".encodeToByteArray()
    val buffer = ByteArray(prefix.size + length + suffix.size)
    prefix.copyInto(buffer)
    if (bytes != null) {
      check(Base64.encodeIntoByteArray(bytes, buffer, destinationOffset = prefix.size) == length)
    } else {
      checkNotNull(encoded).forEachIndexed { i, ch -> buffer[prefix.size + i] = ch.code.toByte() }
    }
    suffix.copyInto(buffer, prefix.size + length)
    return buffer
  }
}

class TranscriptionResult internal constructor(
  val model: String,
  /** Null on receipt-only replay. Empty text represents silence. */
  val text: String?,
  val seconds: Double?,
  val aipay: AIPayReceipt,
  val requestKeys: RequestKeys,
  /** The complete response including verbose segments and words when supplied. */
  val raw: JsonElement,
)

/** Vectors in input order. A receipt-only replay has an empty list and a null width. */
class EmbeddingBatchResult internal constructor(
  val model: String,
  val vectors: List<FloatArray>,
  val dimensions: Int?,
  val aipay: AIPayReceipt,
  val requestKeys: RequestKeys,
)

/** Vectors by document, then chunk. A receipt-only replay has no documents or width. */
class EmbeddingGroupedResult internal constructor(
  val model: String,
  val documents: List<List<FloatArray>>,
  val dimensions: Int?,
  val aipay: AIPayReceipt,
  val requestKeys: RequestKeys,
)

class EmbeddingItem internal constructor(val embedding: List<Double>)

class EmbeddingResult internal constructor(
  val model: String,
  /** Empty for a receipt-only replay. */
  val data: List<EmbeddingItem>,
  val aipay: AIPayReceipt,
  val requestKeys: RequestKeys,
  val raw: JsonElement,
)

/** Opaque base64 data. Never insert SVG into a document as markup. */
class GeneratedImage internal constructor(val b64Json: String, val mediaType: String)

class ImageGenerationResult internal constructor(
  val model: String,
  /** Empty for a receipt-only replay. */
  val data: List<GeneratedImage>,
  val aipay: AIPayReceipt,
  val requestKeys: RequestKeys,
  val raw: JsonElement,
)

class AIPayAudioClient internal constructor(val transcriptions: AIPayTranscriptionsClient)

class AIPayTranscriptionsClient internal constructor(private val core: ClientCore) {
  /** Use a format and a response format published for this model. Only one POST. */
  suspend fun create(
    model: String,
    inputAudio: TranscriptionAudio,
    language: String? = null,
    prompt: String? = null,
    responseFormat: String? = null,
    idempotencyKey: String? = null,
    replayKey: String? = null,
    provider: ProviderPrivacy? = null,
  ): TranscriptionResult = withContext(Dispatchers.Default) {
    val payload = buildJsonObject {
      put("model", model)
      provider?.let { put("provider", it.toJson()) }
      put("input_audio", buildJsonObject {
        put("format", inputAudio.format)
      })
      language?.let { put("language", it) }
      prompt?.let { put("prompt", it) }
      responseFormat?.let { put("response_format", it) }
    }
    core.postMedia(
      "/v1/audio/transcriptions", payload, idempotencyKey, replayKey, body = inputAudio.requestBytes(payload),
    ) { json, receipt, keys ->
      val text = json["text"].stringValue
      val seconds = json["usage"]["seconds"].doubleValue
      if ("usage" in json) {
        check(json["usage"]["type"].stringValue == "duration" && seconds != null && seconds >= 0)
      }
      if ("text" in json) check(text != null && seconds != null) else check(receipt.replayed == true)
      TranscriptionResult(model, text, seconds, receipt, keys, json)
    }
  }
}

class AIPayEmbeddingsClient internal constructor(private val core: ClientCore) {
  /** Embed one batch in one POST. Check the model's Base64 limit before sending. */
  suspend fun createBatch(
    model: String,
    inputs: List<String>,
    dimensions: Int? = null,
    inputType: String? = null,
    idempotencyKey: String? = null,
    replayKey: String? = null,
    provider: ProviderPrivacy? = null,
  ): EmbeddingBatchResult {
    val texts = inputs.toList()
    return withContext(Dispatchers.Default) {
      require(texts.isNotEmpty() && texts.none { it.isEmpty() })
      require(inputType == null || inputType == "document" || inputType == "query")
      indexed(
        model, JsonArray(texts.map { JsonPrimitive(it) }), List(texts.size) { 1 },
        dimensions, inputType, idempotencyKey, replayKey, provider,
      )
    }
  }

  /** Keep document boundaries and return vectors in the original chunk order. */
  suspend fun createGrouped(
    model: String,
    documents: List<List<String>>,
    dimensions: Int? = null,
    idempotencyKey: String? = null,
    replayKey: String? = null,
    provider: ProviderPrivacy? = null,
  ): EmbeddingGroupedResult {
    val groups = documents.map { it.toList() }
    return withContext(Dispatchers.Default) {
      require(groups.isNotEmpty() && groups.all { chunks -> chunks.isNotEmpty() && chunks.none { it.isEmpty() } })
      val batch = indexed(
        model, JsonArray(groups.map { chunks -> JsonArray(chunks.map { JsonPrimitive(it) }) }),
        groups.map { it.size }, dimensions, "document", idempotencyKey, replayKey, provider,
      )
      var offset = 0
      val vectors = if (batch.vectors.isEmpty()) emptyList() else groups.map { chunks ->
        val start = offset
        offset += chunks.size
        batch.vectors.subList(start, offset)
      }
      EmbeddingGroupedResult(model, vectors, batch.dimensions, batch.aipay, batch.requestKeys)
    }
  }

  private suspend fun indexed(
    model: String,
    input: JsonArray,
    counts: List<Int>,
    dimensions: Int?,
    inputType: String?,
    idempotencyKey: String?,
    replayKey: String?,
    provider: ProviderPrivacy?,
  ): EmbeddingBatchResult {
    require(dimensions == null || dimensions in 1..16_384)
    val payload = buildJsonObject {
      put("model", model)
      provider?.let { put("provider", it.toJson()) }
      put("input", input)
      put("encoding_format", "base64")
      dimensions?.let { put("dimensions", it) }
      inputType?.let { put("input_type", it) }
    }
    val expected = counts.sum()
    return core.postMedia("/v1/embeddings", payload, idempotencyKey, replayKey, 4_194_304) { json, receipt, keys ->
      check(json["object"].stringValue == "list")
      val items = checkNotNull(json["data"].arrayValue)
      check(items.size == expected || (items.isEmpty() && receipt.replayed == true))
      json["usage"]?.let {
        val tokens = checkNotNull(it["prompt_tokens"].longValue)
        check(tokens >= 0 && it["total_tokens"].longValue == tokens)
      }
      val hasDocuments = inputType == "document" || items.firstOrNull()["document_index"] != null
      val docs = IntArray(items.size)
      if (hasDocuments && items.isNotEmpty()) {
        check(inputType != "query")
        var cursor = 0
        counts.forEachIndexed { index, count -> repeat(count) { docs[cursor++] = index } }
      }
      val resized = dimensions != null && receipt.ignoredParameters?.contains("dimensions") != true
      val ordered = arrayOfNulls<FloatArray>(items.size)
      var width: Int? = null
      for (item in items) {
        check(item["object"].stringValue == "embedding")
        val i = checkNotNull(item["index"].intValue)
        check(i in ordered.indices && ordered[i] == null)
        if (hasDocuments) check(item["document_index"].intValue == docs[i])
        else check(item["document_index"] == null)
        val encoded = checkNotNull(item["embedding"].stringValue)
        check(encoded.length in 1..87_384)
        val bytes = Base64.decode(encoded)
        check(bytes.size in 4..65_536 && bytes.size % 4 == 0 && Base64.encode(bytes) == encoded)
        val count = bytes.size / 4
        check((!resized || count == dimensions) && (width == null || count == width))
        width = count
        val vector = FloatArray(count)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector)
        check(vector.all { it.isFinite() })
        ordered[i] = vector
      }
      EmbeddingBatchResult(model, ordered.map { checkNotNull(it) }, width, receipt, keys)
    }
  }

  /** One text string and one float vector. Needs ai.embeddings.create and wallet.charge. */
  suspend fun create(
    model: String,
    input: String,
    encodingFormat: String? = null,
    idempotencyKey: String? = null,
    replayKey: String? = null,
    inputType: String? = null,
    provider: ProviderPrivacy? = null,
  ): EmbeddingResult = withContext(Dispatchers.Default) {
    require(input.isNotEmpty() && input.encodeToByteArray().size <= 32_768)
    require(encodingFormat == null || encodingFormat == "float")
    require(inputType == null || inputType == "query" || inputType == "document")
    val payload = buildJsonObject {
      put("model", model)
      provider?.let { put("provider", it.toJson()) }
      put("input", input)
      encodingFormat?.let { put("encoding_format", it) }
      inputType?.let { put("input_type", it) }
    }
    core.postMedia("/v1/embeddings", payload, idempotencyKey, replayKey, 1_048_576) { json, receipt, keys ->
      check(json["object"].stringValue == "list")
      val items = checkNotNull(json["data"].arrayValue)
      check(items.size == 1 || (items.isEmpty() && receipt.replayed == true))
      val data = items.map { item ->
        check(item["object"].stringValue == "embedding" && item["index"].intValue == 0)
        val values = checkNotNull(item["embedding"].arrayValue)
        check(values.size in 1..16_384)
        EmbeddingItem(values.map { checkNotNull(it.doubleValue) })
      }
      json["usage"]?.let {
        val tokens = checkNotNull(it["prompt_tokens"].longValue)
        check(tokens >= 0 && it["total_tokens"].longValue == tokens)
      }
      EmbeddingResult(model, data, receipt, keys, json)
    }
  }
}

class AIPayImagesClient internal constructor(private val core: ClientCore) {
  /** Generates both keys by default. Save them with the payload for encrypted image recovery. */
  suspend fun generate(
    model: String,
    prompt: String,
    n: Int? = null,
    aspectRatio: String? = null,
    outputFormat: String? = null,
    idempotencyKey: String? = null,
    replayKey: String? = null,
    provider: ProviderPrivacy? = null,
  ): ImageGenerationResult = withContext(Dispatchers.Default) {
    require(prompt.isNotEmpty() && prompt.encodeToByteArray().size <= 16_384 && (n ?: 1) in 1..10)
    val payload = buildJsonObject {
      put("model", model)
      provider?.let { put("provider", it.toJson()) }
      put("prompt", prompt)
      n?.let { put("n", it) }
      aspectRatio?.let { put("aspect_ratio", it) }
      outputFormat?.let { put("output_format", it) }
    }
    core.postMedia("/v1/images", payload, idempotencyKey, replayKey ?: generateReplayKey()) { json, receipt, keys ->
      val items = checkNotNull(json["data"].arrayValue)
      check(items.size <= (n ?: 1))
      if (items.isEmpty()) check(receipt.replayed == true) else check((json["created"].longValue ?: -1L) >= 0)
      var decodedBytes = 0
      val data = items.map { item ->
        val bytes = checkNotNull(item["b64_json"].stringValue)
        val type = checkNotNull(item["media_type"].stringValue)
        check(validBase64(bytes, 16_777_216))
        check(type in listOf("image/png", "image/jpeg", "image/webp", "image/svg+xml"))
        val padding = if (bytes.endsWith("==")) 2 else if (bytes.endsWith("=")) 1 else 0
        decodedBytes += bytes.length / 4 * 3 - padding
        check(decodedBytes <= 12_582_912)
        GeneratedImage(bytes, type)
      }
      json["usage"]?.let {
        val count = checkNotNull(it["image_count"].intValue)
        check(count >= 0 && (items.isEmpty() || count == items.size))
      }
      ImageGenerationResult(model, data, receipt, keys, json)
    }
  }
}

private fun validBase64(value: String, maximum: Int): Boolean {
  if (value.isEmpty() || value.length > maximum || value.length % 4 != 0) return false
  var padding = 0
  for (c in value) {
    when (c) {
      '=' -> if (++padding > 2) return false
      in 'a'..'z', in 'A'..'Z', in '0'..'9', '+', '/' -> if (padding != 0) return false
      else -> return false
    }
  }
  return true
}
