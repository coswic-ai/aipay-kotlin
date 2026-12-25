package ai.coswic.aipay

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The receipt of one request (`aipay` in the response): what the user was charged and why.
 *
 * Amounts are integer µUSD (1 USD = 1,000,000 µUSD) as strings of digits, exactly as the server sent them;
 * use `BigInteger` or `Long` to do arithmetic, never floating point. Fields a server does not send are
 * null; [raw] keeps everything verbatim. Field names follow the TypeScript SDK (`cost_uusd` → `costUUsd`).
 */
data class AIPayReceipt(
  val usageEventId: String?,
  val holdId: String?,
  /** The amount held before the request ran (the most it could cost). */
  val amountMaxUUsd: String?,
  /** The amount charged. */
  val costUUsd: String?,
  val breakdown: Breakdown?,
  val currency: String?,
  /** The charge was capped at the hold. */
  val clamped: Boolean?,
  /** This response is a same-key resend of an already-settled request (nothing charged again). */
  val replayed: Boolean?,
  val requestId: String?,
  val pricingSemanticsVersion: Int?,
  val pricingPolicy: String?,
  val markupBps: Int?,
  val catalogPricingVersion: Int?,
  val priceSnapshotHash: String?,
  val referenceFetchedAt: String?,
  val referenceValidUntil: String?,
  val referencePricesPerMillionUUsd: Map<String, String>?,
  val retailPricesPerMillionUUsd: Map<String, String>?,
  val referenceBaseUUsd: String?,
  val aipayMarkupUUsd: String?,
  val modelChargeUUsd: String?,
  val appServiceFeeUUsd: String?,
  val usageTaxUUsd: String?,
  /** Everything charged for this request, fees and tax included. */
  val totalChargedUUsd: String?,
  /** Metered units (tokens and the like) by unit name. */
  val usage: Map<String, Double>?,
  val note: String?,
  val settlementState: String?,
  val computed: Computed?,
  val componentShortfall: ComponentShortfall?,
  val raw: JsonElement,
) {
  val ignoredParameters: List<String>? get() = raw["ignored_parameters"].arrayValue?.mapNotNull { it.stringValue }
  /** Selected threshold, zero for base rates and null when no tier applies. */
  val priceTierAfterPromptTokens: Int? get() = raw["price_tier_after_prompt_tokens"].intValue
  val appliedMaxOutputTokens: Int? get() = raw["applied_max_output_tokens"].intValue

  data class Breakdown(val providerCostUUsd: String?, val platformFeeUUsd: String?, val appMarginUUsd: String?)

  data class Computed(
    val referenceBaseUUsd: String?,
    val aipayMarkupUUsd: String?,
    val modelChargeUUsd: String?,
    val appServiceFeeUUsd: String?,
    val usageTaxUUsd: String?,
    val totalUUsd: String?,
  )

  data class ComponentShortfall(
    val referenceBaseUUsd: String?,
    val aipayMarkupUUsd: String?,
    val appServiceFeeUUsd: String?,
    val usageTaxUUsd: String?,
    val totalUUsd: String?,
  )

  internal companion object {
    fun fromJson(json: JsonElement): AIPayReceipt {
      val breakdown =
        (json["breakdown"] as? JsonObject)?.let {
          Breakdown(it["provider_cost_uusd"].stringValue, it["platform_fee_uusd"].stringValue, it["app_margin_uusd"].stringValue)
        }
      val computed =
        (json["computed"] as? JsonObject)?.let {
          Computed(
            it["reference_base_uusd"].stringValue,
            it["aipay_markup_uusd"].stringValue,
            it["model_charge_uusd"].stringValue,
            it["app_service_fee_uusd"].stringValue,
            it["usage_tax_uusd"].stringValue,
            it["total_uusd"].stringValue,
          )
        }
      val shortfall =
        (json["component_shortfall"] as? JsonObject)?.let {
          ComponentShortfall(
            it["reference_base_uusd"].stringValue,
            it["aipay_markup_uusd"].stringValue,
            it["app_service_fee_uusd"].stringValue,
            it["usage_tax_uusd"].stringValue,
            it["total_uusd"].stringValue,
          )
        }
      val usage =
        (json["usage"] as? JsonObject)?.let { members ->
          buildMap { for ((unit, value) in members) value.doubleValue?.let { put(unit, it) } }
        }
      return AIPayReceipt(
        usageEventId = json["usage_event_id"].stringValue,
        holdId = json["hold_id"].stringValue,
        amountMaxUUsd = json["amount_max_uusd"].stringValue,
        costUUsd = json["cost_uusd"].stringValue,
        breakdown = breakdown,
        currency = json["currency"].stringValue,
        clamped = json["clamped"].boolValue,
        replayed = json["replayed"].boolValue,
        requestId = json["request_id"].stringValue,
        pricingSemanticsVersion = json["pricing_semantics_version"].intValue,
        pricingPolicy = json["pricing_policy"].stringValue,
        markupBps = json["markup_bps"].intValue,
        catalogPricingVersion = json["catalog_pricing_version"].intValue,
        priceSnapshotHash = json["price_snapshot_hash"].stringValue,
        referenceFetchedAt = json["reference_fetched_at"].stringValue,
        referenceValidUntil = json["reference_valid_until"].stringValue,
        referencePricesPerMillionUUsd = json["reference_prices_per_million_uusd"].stringMap,
        retailPricesPerMillionUUsd = json["retail_prices_per_million_uusd"].stringMap,
        referenceBaseUUsd = json["reference_base_uusd"].stringValue,
        aipayMarkupUUsd = json["aipay_markup_uusd"].stringValue,
        modelChargeUUsd = json["model_charge_uusd"].stringValue,
        appServiceFeeUUsd = json["app_service_fee_uusd"].stringValue,
        usageTaxUUsd = json["usage_tax_uusd"].stringValue,
        totalChargedUUsd = json["total_charged_uusd"].stringValue,
        usage = usage,
        note = json["note"].stringValue,
        settlementState = json["settlement_state"].stringValue,
        computed = computed,
        componentShortfall = shortfall,
        raw = json,
      )
    }
  }
}
