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
  val verbosity: Boolean? get() = raw["verbosity"].boolValue
  /** True when this route accepts POST /v1/messages. Check ModelInfo.isAvailable separately. */
  val supportsMessages: Boolean get() = raw["messages_api"]["endpoint"].stringValue == "/v1/messages"
  /** Choices for function tools. null means no list was published. With tools, auto is the default. */
  val toolChoiceModes: List<String>? get() = raw["tool_choice_modes"].stringArray
  /** Values for Messages tool_choice.type. The "tool" choice also needs a name. */
  val messagesToolChoiceModes: List<String>? get() = raw["messages_api"]["tool_choice_modes"].stringArray
  val responsesToolChoiceModes: List<String>? get() = raw["responses_api"]["tool_choice_modes"].stringArray
  val supportsResponses: Boolean get() = raw["responses_api"]["endpoint"].stringValue == "/v1/responses"
  val webSearchMaxUses: Int? get() = raw["web_search"]["max_uses_limit"].intValue
  val webSearchPriceUsd: String? get() = raw["web_search"]["per_search_retail_usd"].stringValue
  val webSearchEngines: List<String>
    get() = raw["web_search"]["engines"].stringArray ?: listOfNotNull(raw["web_search"]["engine"].stringValue)
  /** Price per search in USD, or null if this mode is unavailable. */
  fun exaSearchPriceUsd(mode: String = "auto"): String? =
    raw["web_search"]["exa"]["modes"][mode]["per_search_retail_usd"].stringValue
  val exaMaxResults: Int? get() = raw["web_search"]["exa"]["max_results_limit"].intValue
  val exaMaxCharacters: Int? get() = raw["web_search"]["exa"]["max_characters_limit"].intValue
  val exaDefaultMaxResults: Int? get() = raw["web_search"]["exa"]["default_max_results"].intValue
  val exaDefaultMaxCharacters: Int? get() = raw["web_search"]["exa"]["default_max_characters"].intValue
  val exaMaxInputTokensPerRound: Int? get() = raw["web_search"]["exa"]["max_input_tokens_per_round"].intValue
  val samplingParameters: List<String> get() = raw["sampling_parameters"].stringArray.orEmpty()
  val cacheControlTtls: List<String> get() = raw["prompt_cache"]["cache_control_ttls"].stringArray.orEmpty()
  val reasoningMandatory: Boolean? get() = raw["reasoning"]["mandatory"].boolValue
  val canDisableReasoning: Boolean get() = raw["reasoning"]["can_disable"].boolValue == true
  val supportedEfforts: List<String> get() = raw["reasoning"]["supported_efforts"].stringArray.orEmpty()
  val supportsReasoningMaxTokens: Boolean get() = raw["reasoning"]["supports_max_tokens"].boolValue == true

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
  /** True only when all reachable endpoints were listed for zero data retention (ZDR)
   * and explicitly excluded Safety Retention. Null when unknown. Routes can change. */
  val upstreamZeroDataRetention: Boolean?,
  val raw: JsonElement,
  val supportsZeroDataRetention: Boolean? = null,
  val textContextTokens: Int? = null,
) {
  /** Announced upstream retirement date (YYYY-MM-DD, UTC). */
  val expirationDate: String? get() = raw["expiration_date"].stringValue

  /** AI Pay's planned end of price renewals (UTC). Check availability separately. */
  val stopSellingAt: String? get() = raw["aipay"]["stop_selling_at"].stringValue

  /** Additional output reserved once per request. The requested limit is unchanged. */
  val extraOutputTokensReserved: Int? get() = raw["aipay"]["extra_output_tokens_reserved"].intValue

  /** Token allowance for images alone. Text and output are reserved separately. */
  data class ImageEstimate(
    val smallMaxSidePixels: Int,
    val smallImageTokens: Int,
    val tileSidePixels: Int,
    val tokensPerTile: Int,
    val initialMultiplier: Int,
  )

  val imageInputReservationLimit: Int?
    get() {
      val info = raw["aipay"]["image_input"]
      return info["max_input_tokens_reserved"].intValue ?: info["input_tokens_reserved"].intValue
    }

  val imageInputEstimate: ImageEstimate?
    get() {
      val info = raw["aipay"]["image_input"]
      if (info["reservation"].stringValue != "content_estimate") return null
      val fields = info["estimate"]
      fun positive(key: String) = fields[key].intValue?.takeIf { it > 0 }
      return ImageEstimate(
        positive("small_max_side_pixels") ?: return null,
        positive("small_image_tokens") ?: return null,
        positive("tile_side_pixels") ?: return null,
        positive("tokens_per_tile") ?: return null,
        positive("initial_multiplier") ?: return null,
      )
    }

  private val embedding: JsonElement? get() = raw["aipay"]["embedding"]
  val embeddingDimensions: Int? get() = embedding["dimensions"].intValue
  val supportsEmbeddingDimensions: Boolean get() = embedding["dimensions_parameter"].boolValue == true
  val supportsGroupedEmbeddings: Boolean get() = embedding["contextual_documents"].boolValue == true
  val supportsBatchEmbeddings: Boolean get() = embedding["batch"].boolValue == true
  /** Maximum total texts or chunks for the two batch methods. */
  val maxEmbeddingBatchSize: Int? get() = embedding["max_batch_size_base64"].intValue

  /** Whole-request rates for a total prompt count strictly above [afterPromptTokens]. */
  data class InputPriceTier(
    val afterPromptTokens: Int,
    val referencePricesPerMillionUUsd: Map<String, String>,
    val retailPricesPerMillionUUsd: Map<String, String>,
  )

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
    /** Additional rates, ordered by increasing threshold. Empty for flat prices. */
    val inputPriceTiers: List<InputPriceTier> = emptyList(),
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
            inputPriceTiers = a["input_price_tiers"].arrayValue?.mapNotNull { band ->
              InputPriceTier(
                afterPromptTokens = band["after_prompt_tokens"].intValue?.takeIf { it > 0 } ?: return@mapNotNull null,
                referencePricesPerMillionUUsd = band["reference_prices_per_million_uusd"].stringMap ?: return@mapNotNull null,
                retailPricesPerMillionUUsd = band["retail_prices_per_million_uusd"].stringMap ?: return@mapNotNull null,
              )
            }.orEmpty(),
          ),
        defaultMaxOutputTokens = a["default_max_output_tokens"].intValue,
        hardMaxOutputTokens = a["hard_max_output_tokens"].intValue,
        inputTokenCap = a["input_token_cap"].intValue,
        textContextTokens = a["text_context_tokens"].intValue,
        inputModalities = a["input_modalities"].stringArray,
        outputModalities = a["output_modalities"].stringArray,
        upstreamQuantization = a["upstream_quantization"].stringArray,
        upstreamZeroDataRetention = a["upstream_zero_data_retention"].boolValue,
        supportsZeroDataRetention = a["supports_zero_data_retention"].boolValue,
        raw = json,
      )
    }
  }
}
