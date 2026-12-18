package ai.coswic.aipay

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Whether a request to a model would be accepted right now. */
data class ModelAvailability(val status: String, val reason: String?, val checkedAt: String?) {
  val isAvailable: Boolean get() = status == "available"
}

/** What a model accepts and produces, as AI Pay admits it (not every combination is guaranteed). */
data class ModelCapabilities(
  val inputs: List<String>,
  val outputs: List<String>,
  val parameters: Parameters,
  val raw: JsonElement,
) {
  data class Parameters(
    val tools: Boolean,
    val toolChoice: Boolean,
    val parallelToolCalls: Boolean,
    val responseFormatJsonObject: Boolean,
    val responseFormatJsonSchema: Boolean,
    val logprobs: Boolean,
    val topLogprobs: Boolean,
  )

  internal companion object {
    fun fromJson(json: JsonElement?): ModelCapabilities? {
      if (json !is JsonObject) return null
      val p = json["parameters"]
      return ModelCapabilities(
        inputs = json["inputs"].stringArray ?: emptyList(),
        outputs = json["outputs"].stringArray ?: emptyList(),
        parameters =
          Parameters(
            tools = p["tools"].boolValue ?: false,
            toolChoice = p["tool_choice"].boolValue ?: false,
            parallelToolCalls = p["parallel_tool_calls"].boolValue ?: false,
            responseFormatJsonObject = p["response_format_json_object"].boolValue ?: false,
            responseFormatJsonSchema = p["response_format_json_schema"].boolValue ?: false,
            logprobs = p["logprobs"].boolValue ?: false,
            topLogprobs = p["top_logprobs"].boolValue ?: false,
          ),
        raw = json,
      )
    }
  }
}

/**
 * One row of the public catalog (`GET /v1/models`). Prices here are for estimates; the authoritative amount
 * is always the receipt. Newer fields can be null on older servers.
 */
data class ModelInfo(
  /** The exact model id to send. */
  val id: String,
  val ownedBy: String?,
  /** `chat` (also when the server omits it), `embeddings`, `images`, … */
  val operation: String,
  val availability: ModelAvailability?,
  val capabilities: ModelCapabilities?,
  val pricing: Pricing,
  val defaultMaxOutputTokens: Int?,
  val hardMaxOutputTokens: Int?,
  val inputTokenCap: Int?,
  val inputModalities: List<String>?,
  val outputModalities: List<String>?,
  val upstreamQuantization: List<String>?,
  val upstreamZeroDataRetention: Boolean?,
  val raw: JsonElement,
) {
  data class Pricing(
    /** µUSD per million units by unit (`in_tok`, `out_tok`, …), as strings of digits. */
    val pricesPerMillionUUsd: Map<String, String>,
    val pricingPolicy: String?,
    val markupBps: Int?,
    /** When this price edition expires (RFC 3339). */
    val validUntil: String?,
    val currency: String?,
    val pricingVersion: Int?,
    val effectiveFrom: String?,
  )

  val isChat: Boolean get() = operation == "chat"
  val isAvailable: Boolean get() = availability?.isAvailable ?: false

  internal companion object {
    fun fromJson(json: JsonElement): ModelInfo? {
      val id = json["id"].stringValue ?: return null
      val a = json["aipay"] ?: JsonObject(emptyMap())
      val availabilityStatus = a["availability"]["status"].stringValue
      return ModelInfo(
        id = id,
        ownedBy = json["owned_by"].stringValue,
        operation = a["operation"].stringValue ?: "chat",
        availability =
          availabilityStatus?.let {
            ModelAvailability(it, a["availability"]["reason"].stringValue, a["availability"]["checked_at"].stringValue)
          },
        capabilities = ModelCapabilities.fromJson(a["capabilities"]),
        pricing =
          Pricing(
            pricesPerMillionUUsd = a["prices_per_million_uusd"].stringMap ?: emptyMap(),
            pricingPolicy = a["pricing_policy"].stringValue,
            markupBps = a["markup_bps"].intValue,
            validUntil = a["valid_until"].stringValue,
            currency = a["currency"].stringValue,
            pricingVersion = a["pricing_version"].intValue,
            effectiveFrom = a["effective_from"].stringValue,
          ),
        defaultMaxOutputTokens = a["default_max_output_tokens"].intValue,
        hardMaxOutputTokens = a["hard_max_output_tokens"].intValue,
        inputTokenCap = a["input_token_cap"].intValue,
        inputModalities = a["input_modalities"].stringArray,
        outputModalities = a["output_modalities"].stringArray,
        upstreamQuantization = a["upstream_quantization"].stringArray,
        upstreamZeroDataRetention = a["upstream_zero_data_retention"].boolValue,
        raw = json,
      )
    }
  }
}
