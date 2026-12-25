package ai.coswic.aipay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.math.BigInteger
import kotlin.random.Random

/** Supplies the user's access token to [AIPayClient]. [AIPaySession] is the usual one. */
interface AIPayAccessTokenProvider {
  /** A token that is valid now (renewed first when it is about to expire). */
  suspend fun accessToken(): String

  /**
   * The API answered 401 to [rejectedAccessToken]: return a newer token to resend the same request with, or
   * null when there is none (the 401 is then thrown).
   */
  suspend fun refreshAfterUnauthorized(rejectedAccessToken: String): String?
}

/** A fixed access token: no renewal (a 401 is thrown as it is). */
internal class StaticAccessToken(private val token: String) : AIPayAccessTokenProvider {
  override suspend fun accessToken(): String = token

  override suspend fun refreshAfterUnauthorized(rejectedAccessToken: String): String? = null
}

/** Clock, sleep and jitter, replaceable in tests. */
internal class AIPayEnvironment(
  val now: () -> Long = System::currentTimeMillis,
  val sleep: suspend (Long) -> Unit = { delay(it) },
  val jitterMillis: () -> Long = { Random.nextLong(0, 100) },
)

/**
 * A client bound to one user's authorization.
 *
 * - `chat.completions.create` / `stream`: an Idempotency-Key (UUID) is generated for every request, and a
 *   Replay-Key when `autoReplayKey` is on. Every error a request ends with keeps that pair
 *   ([requestKeysOf]): resend the same payload with it to learn the outcome of a lost response.
 * - Automatic chat retries, with the same keys and exponential backoff that honors `Retry-After`: only
 *   [ProviderError] with `retryable == true`, [RateLimitedError], and a request that got no response. A
 *   same-key POST is not read-only. Unknown-outcome errors, error frames inside a stream and failures while
 *   reading a response body are never retried automatically, nor is anything after cancellation.
 * - A chat 401 makes the token provider renew the token once and the same request is sent again (same keys):
 *   nothing ran on a 401.
 * - Chat 422 `budget_exceeded`: by default `maxTokens` is shrunk to the server-priced output ceiling and the request is
 *   sent once more with new keys (a 422 ran nothing and took no key; the payload changed).
 *
 * Cancelling the calling coroutine cancels the request; the request may still have run. To be able to
 * recover a request you might cancel, set its keys yourself ([ChatParams.withNewKeys]) and keep them.
 *
 * Media calls send one POST. A 401 is returned to the caller without automatic renewal or retry.
 * Tokens and the Replay-Key travel only in headers; the SDK logs nothing.
 */
class AIPayClient internal constructor(
  baseUrl: String,
  tokenProvider: AIPayAccessTokenProvider,
  options: Options,
  transport: AIPayHttpTransport,
  environment: AIPayEnvironment,
) {
  /**
   * A client for a token provider ([AIPaySession] keeps and renews the tokens: the usual case).
   *
   * @throws IllegalArgumentException when [baseUrl] is not https (http only on 127.0.0.1 or localhost).
   */
  constructor(
    baseUrl: String,
    tokenProvider: AIPayAccessTokenProvider,
    options: Options = Options(),
    transport: AIPayHttpTransport = OkHttpTransport.shared,
  ) : this(baseUrl, tokenProvider, options, transport, AIPayEnvironment())

  /** A client for a fixed access token (15 minutes; no renewal). */
  constructor(
    baseUrl: String,
    accessToken: String,
    options: Options = Options(),
    transport: AIPayHttpTransport = OkHttpTransport.shared,
  ) : this(baseUrl, StaticAccessToken(accessToken), options, transport, AIPayEnvironment())

  data class Options(
    /** Retries of retryable errors (default 2; the one 422 shrink and the one 401 renewal not counted). */
    val maxRetries: Int = 2,
    /**
     * Generate a Replay-Key for every chat request (default false). With it, a lost response can be
     * recovered verbatim within 15 minutes by resending the same keys; without it the Idempotency-Key still
     * returns the receipt. Off by default because every Replay-Key costs the server a deliberately slow key
     * derivation.
     */
    val autoReplayKey: Boolean = false,
    /** On 422, shrink `maxTokens` to the server-priced output ceiling and retry once with new keys (default true). */
    val shrinkOnBudgetExceeded: Boolean = true,
  )

  internal val core = ClientCore(baseUrl, tokenProvider, options, transport, environment)

  val chat: Chat = Chat(ChatCompletions(core))
  val models: Models = Models(core)
  val audio = AIPayAudioClient(AIPayTranscriptionsClient(core))
  val embeddings = AIPayEmbeddingsClient(core)
  val images = AIPayImagesClient(core)
  val messages = AIPayMessagesClient(core)
  val responses = AIPayResponsesClient(core)

  class Chat internal constructor(val completions: ChatCompletions)

  /** `POST /v1/chat/completions`. */
  class ChatCompletions internal constructor(private val core: ClientCore) {
    /** A non-streaming chat request. The response carries the receipt (`aipay`). */
    suspend fun create(params: ChatParams): ChatCompletion =
      when (val outcome = core.sendChat(params, stream = false)) {
        is ChatOutcome.Completion -> outcome.completion
        is ChatOutcome.Events -> {
          outcome.response.close()
          throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, outcome.response.status, UnexpectedEventStream(), outcome.keys)
        }
      }

    /**
     * A streaming chat request. Errors before the stream opens (401, 402, 422, 429, 503 …) are thrown here;
     * errors after it opens are thrown while collecting, and a stream that ends without its receipt throws
     * [StreamTruncatedError]. Collect it once (or [ChatStream.close] it).
     */
    suspend fun stream(params: ChatParams): ChatStream =
      when (val outcome = core.sendChat(params, stream = true)) {
        is ChatOutcome.Completion -> ChatStream(outcome.keys, null, outcome.completion)
        is ChatOutcome.Events -> ChatStream(outcome.keys, outcome.response, null)
      }
  }

  /** `GET /v1/models` (public: sent without the user's token). */
  class Models internal constructor(private val core: ClientCore) {
    /**
     * The catalog, cached for at most 30 seconds and never past the earliest `valid_until`. Prices here are
     * only for estimates; the authoritative amount is always the receipt.
     */
    suspend fun list(): List<ModelInfo> = core.listModels()
  }
}

internal class UnexpectedEventStream : Exception("a non-streaming request received an event stream")

internal class InvalidJsonBody : Exception("the response body is not JSON")

internal sealed class ChatOutcome {
  class Completion(val completion: ChatCompletion, val keys: RequestKeys) : ChatOutcome()

  class Events(val response: AIPayHttpResponse, val keys: RequestKeys) : ChatOutcome()
}

private const val BACKOFF_BASE_MILLIS = 250L
private const val RATE_LIMIT_BACKOFF_MILLIS = 1000L
private const val MODELS_CACHE_MILLIS = 30_000L

internal class ClientCore(
  baseUrl: String,
  private val tokenProvider: AIPayAccessTokenProvider,
  private val options: AIPayClient.Options,
  private val transport: AIPayHttpTransport,
  private val environment: AIPayEnvironment,
) {
  private val baseUrl = baseUrl.removeSuffix("/")

  init {
    require(isSecureBaseUrl(this.baseUrl)) {
      "AI Pay: the API base URL must use https (http only for 127.0.0.1 or localhost; got $baseUrl)"
    }
  }
  private val modelsMutex = Mutex()
  private var cachedModels: List<ModelInfo>? = null
  private var cacheExpiresAt = Long.MIN_VALUE

  /** One POST. Keep the keys on failure, including malformed responses after settlement. */
  suspend fun <T> postMedia(
    path: String, payload: JsonObject, idempotencyKey: String?, replayKey: String?,
    limit: Int = 16_908_288, body: ByteArray = payload.toString().encodeToByteArray(),
    decode: (JsonObject, AIPayReceipt, RequestKeys) -> T,
  ): T {
    val id = idempotencyKey ?: AIPayCrypto.randomUuid()
    require(id.length in 1..200 && id.trim() == id && id.all { it.code in 32..126 })
    if (replayKey != null) {
      require(replayKey.length in 24..200 && replayKey.toSet().size >= 12 && replayKey.all { it.code in 33..126 })
    }
    val keys = RequestKeys(id, replayKey)
    val response =
      try {
        val token = tokenProvider.accessToken()
        currentCoroutineContext().ensureActive()
        val headers = linkedMapOf(
          "Authorization" to "Bearer $token",
          "Content-Type" to "application/json",
          "Idempotency-Key" to id,
        )
        if (replayKey != null) headers["Replay-Key"] = replayKey
        transport.send(AIPayHttpRequest("POST", baseUrl + path, headers, body))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        throw withRequestKeys(e, keys)
      }
    val json =
      try {
        parseJson(response.collectBody(limit).decodeToString(throwOnInvalidSequence = true))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (response.status !in 200..299) throw errorFromEnvelope(response.status, null, keys)
        throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, e, keys)
      } finally {
        response.close()
      }
    if (response.status !in 200..299) throw errorFromEnvelope(response.status, json, keys)
    try {
      check(json is JsonObject && json["model"] == payload["model"])
      val receipt = AIPayReceipt.fromJson(checkNotNull(json["aipay"].objectValue))
      check(receipt.currency == "USD" && isDigits(receipt.costUUsd.orEmpty()))
      check(!receipt.usageEventId.isNullOrEmpty() && !receipt.requestId.isNullOrEmpty())
      return decode(json, receipt, keys)
    } catch (e: Exception) {
      throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, e, keys)
    }
  }

  /** One POST. Preserve the original request keys for caller-directed recovery. */
  suspend fun sendMessages(params: MessagesParams, stream: Boolean): GenerationOutcome<MessagesResponse> =
    sendGeneration(
      GenerationEndpoint.MESSAGES, params.body(stream), params.model, stream,
      params.idempotencyKey, params.replayKey, params.maxTokens, null, ::MessagesResponse,
    )

  suspend fun <T> sendGeneration(
    endpoint: GenerationEndpoint, body: ByteArray, model: String, stream: Boolean,
    idempotencyKey: String?, replayKey: String?, maxTokens: Int?, maxOutputTokens: Int?,
    decode: (JsonObject, RequestKeys) -> T,
  ): GenerationOutcome<T> {
    val id = idempotencyKey ?: AIPayCrypto.randomUuid()
    val replay = replayKey ?: if (options.autoReplayKey) generateReplayKey() else null
    require(id.length in 1..200 && id.all { it.code in 33..126 })
    if (replay != null) {
      require(replay.length in 24..200 && replay.toSet().size >= 12 && replay.all { it.code in 33..126 })
    }
    val keys = RequestKeys(id, replay).withLimits(maxTokens, null, maxOutputTokens)
    val response =
      try {
        val token = tokenProvider.accessToken()
        currentCoroutineContext().ensureActive()
        val headers = linkedMapOf(
          "Authorization" to "Bearer $token",
          "Content-Type" to "application/json",
          "Idempotency-Key" to id,
        )
        if (endpoint == GenerationEndpoint.MESSAGES) headers["Anthropic-Version"] = "2023-06-01"
        if (replay != null) headers["Replay-Key"] = replay
        transport.send(AIPayHttpRequest("POST", baseUrl + endpoint.path, headers, body))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        throw withRequestKeys(e, keys)
      }
    val ok = response.status in 200..299
    val mime = response.header("content-type")?.substringBefore(';')?.trim()
    if (ok && mime.equals("text/event-stream", ignoreCase = true)) {
      return GenerationOutcome.Events(response, keys)
    }
    try {
      val limit = if (ok) 16 * 1024 * 1024 else 2 * 1024 * 1024
      val json = parseJson(response.collectBody(limit).decodeToString(throwOnInvalidSequence = true))
      if (!ok) throw errorFromEnvelope(response.status, json, keys)
      val raw = checkNotNull(json.objectValue)
      check(raw["model"].stringValue == model && (!stream || raw["aipay"]["replayed"].boolValue == true))
      return GenerationOutcome.Complete(decode(raw, keys))
    } catch (e: CancellationException) {
      throw e
    } catch (e: AIPayApiError) {
      throw e
    } catch (e: Exception) {
      if (!ok) throw errorFromEnvelope(response.status, null, keys)
      throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, e, keys)
    } finally {
      response.close()
    }
  }

  suspend fun sendChat(params: ChatParams, stream: Boolean): ChatOutcome {
    val maxRetries = maxOf(0, options.maxRetries)
    var idempotencyKey = params.idempotencyKey ?: AIPayCrypto.randomUuid()
    var replayKey = params.replayKey ?: if (options.autoReplayKey) generateReplayKey() else null
    var requestParams = params
    var shrunk = false
    var renewed = false
    var retriesLeft = maxRetries
    var token = tokenProvider.accessToken()

    while (true) {
      // Cancelled (also while renewing or backing off): send nothing more.
      currentCoroutineContext().ensureActive()
      val keys = RequestKeys(idempotencyKey, replayKey)
        .withLimits(requestParams.maxTokens, requestParams.maxCompletionTokens)
      val headers =
        linkedMapOf(
          "Authorization" to "Bearer $token",
          "Content-Type" to "application/json",
          "Idempotency-Key" to idempotencyKey,
        )
      replayKey?.let { headers["Replay-Key"] = it }
      val request = AIPayHttpRequest("POST", "$baseUrl/v1/chat/completions", headers, chatRequestBody(requestParams, stream))

      val response =
        try {
          transport.send(request)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          // No response: this does not prove the request did not run. A same-key resend keeps the protection
          // of a settled or in-flight request; a cancelled call is never retried.
          val failure = AIPayTransportError(AIPayTransportError.Phase.CONNECTION, null, e, keys)
          if (retriesLeft > 0 && !failure.isCancellation) {
            retriesLeft -= 1
            backoff(maxRetries - retriesLeft, BACKOFF_BASE_MILLIS, null)
            continue
          }
          throw failure
        }

      if (response.status in 200..299) {
        val contentType = response.header("content-type") ?: ""
        if (stream && contentType.contains("text/event-stream")) return ChatOutcome.Events(response, keys)
        // Headers can arrive after settlement while the body is lost: keep the exact keys for a
        // caller-decided recovery; never turn a read or decoding failure into another POST.
        val data =
          try {
            response.collectBody()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, e, keys)
          } finally {
            response.close()
          }
        val json =
          parseJson(data) ?: throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, InvalidJsonBody(), keys)
        try {
          return ChatOutcome.Completion(ChatCompletion.fromJson(json), keys)
        } catch (e: Exception) {
          throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, e, keys)
        }
      }

      val errorBody =
        try {
          response.collectBody()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          null
        } finally {
          response.close()
        }
      val error = errorFromEnvelope(response.status, errorBody?.let(::parseJson), keys)
      val retryAfter = parseRetryAfterMillis(response.header("retry-after"))

      if (response.status == 401 && !renewed) {
        // Nothing runs on a 401: renew once and send the same request (same keys) again.
        renewed = true
        val fresh =
          try {
            tokenProvider.refreshAfterUnauthorized(token)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            // An earlier attempt of this request may have run: whatever ends it keeps its keys.
            throw withRequestKeys(e, keys)
          } ?: throw error
        token = fresh
        continue
      }
      if (error is ProviderError && error.retryable && retriesLeft > 0) {
        retriesLeft -= 1
        backoff(maxRetries - retriesLeft, BACKOFF_BASE_MILLIS, retryAfter)
        continue
      }
      if (error is RateLimitedError && retriesLeft > 0) {
        retriesLeft -= 1
        backoff(maxRetries - retriesLeft, RATE_LIMIT_BACKOFF_MILLIS, retryAfter)
        continue
      }
      if (error is BudgetExceededError && error.reason != "full_input_reserve" &&
        options.shrinkOnBudgetExceeded && !shrunk
      ) {
        val quoted = "max_affordable_output_tokens" in error.details
        val affordable = if (quoted) {
          error.maxAffordableOutputTokens?.toLong()
        } else {
          // Legacy gateways do not include a prompt-aware quote.
          val currency = error.maxAffordableUUsd
          val price = if (currency != null && currency > 0) outputPricePerMillion(params.model) else null
          if (currency != null && price != null) mulDiv(currency, 95L * 1_000_000, price, 100) else null
        }
        if (affordable != null) {
          val current = (params.maxTokens ?: params.maxCompletionTokens)?.toLong()
            ?: (if (quoted) null else defaultMaxTokens(params.model))
          if (affordable >= 1 && affordable > (params.reasoning?.maxTokens ?: 0) && (current == null || affordable < current)) {
            val cap = minOf(affordable, Int.MAX_VALUE.toLong()).toInt()
            requestParams = params.copy(
              maxTokens = if (params.maxTokens != null || params.maxCompletionTokens == null) cap else null,
              maxCompletionTokens = params.maxCompletionTokens?.let { cap },
            )
            shrunk = true
            // 422 = never executed, nothing charged, key not taken; the payload changed, so it is a new
            // request with its own keys.
            idempotencyKey = AIPayCrypto.randomUuid()
            if (replayKey != null) replayKey = generateReplayKey()
            continue
          }
        }
      }
      throw error
    }
  }

  /** Waits `base × 2^(attempt−1)` ms plus up to 100 ms of jitter, and at least [minimum] (Retry-After). */
  private suspend fun backoff(attempt: Int, base: Long, minimum: Long?) {
    val exponent = (attempt - 1).coerceIn(0, 20)
    environment.sleep(maxOf(base * (1L shl exponent) + environment.jitterMillis(), minimum ?: 0))
  }

  suspend fun listModels(): List<ModelInfo> {
    val now = environment.now()
    modelsMutex.withLock {
      val cached = cachedModels
      if (cached != null && now < cacheExpiresAt) return cached
    }
    val response =
      try {
        transport.send(AIPayHttpRequest("GET", "$baseUrl/v1/models"))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        throw AIPayTransportError(AIPayTransportError.Phase.CONNECTION, null, e, null)
      }
    val data =
      try {
        response.collectBody()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (response.status !in 200..299) throw errorFromEnvelope(response.status, null, null)
        throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, e, null)
      } finally {
        response.close()
      }
    if (response.status !in 200..299) throw errorFromEnvelope(response.status, parseJson(data), null)
    val json = parseJson(data) ?: throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, InvalidJsonBody(), null)
    val models = (json["data"].arrayValue ?: emptyList()).mapNotNull(ModelInfo::fromJson)
    // Cache for min(30 seconds, the earliest valid_until): a price edition has an expiry.
    var expiresAt = now + MODELS_CACHE_MILLIS
    for (model in models) {
      val validUntil = model.pricing.validUntil?.let(::parseIso8601Millis)
      if (validUntil != null && validUntil < expiresAt) expiresAt = validUntil
    }
    modelsMutex.withLock {
      cachedModels = models
      cacheExpiresAt = expiresAt
    }
    return models
  }

  /**
   * The retail price per million output tokens in µUSD, or null (no automatic shrinking) when it is unknown
   * or the pricing policy is one this SDK does not know.
   */
  private suspend fun outputPricePerMillion(model: String): Long? {
    val row = modelRow(model) ?: return null
    if (row.raw["aipay"]["input_price_tiers"] != null ||
      row.raw["aipay"]["extra_output_tokens_reserved"] != null) return null
    val text = row.pricing.pricesPerMillionUUsd["out_tok"] ?: return null
    val price = text.takeIf(::isDigits)?.toLongOrNull()?.takeIf { it > 0 } ?: return null
    return when (row.pricing.pricingPolicy) {
      null, "reference_markup_v1", "legacy_retail_share_v1" -> price
      else -> null
    }
  }

  private suspend fun defaultMaxTokens(model: String): Long? = modelRow(model)?.defaultMaxOutputTokens?.toLong()

  private suspend fun modelRow(model: String): ModelInfo? =
    try {
      listModels().firstOrNull { it.id == model }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      null
    }
}

/** The access token travels to the base URL: https, or http on 127.0.0.1 / localhost only. */
internal fun isSecureBaseUrl(baseUrl: String): Boolean {
  val uri =
    try {
      java.net.URI(baseUrl)
    } catch (e: java.net.URISyntaxException) {
      return false
    }
  val host = uri.host
  if (host.isNullOrEmpty()) return false
  return when (uri.scheme?.lowercase()) {
    "https" -> true
    "http" -> isLoopbackHost(host)
    else -> false
  }
}

/** floor(a × b ÷ (c × times)) for non-negative a, b and positive c × times; null when it overflows a Long. */
internal fun mulDiv(a: Long, b: Long, c: Long, times: Long = 1): Long? {
  if (a < 0 || b < 0 || c <= 0 || times <= 0) return null
  val quotient = BigInteger.valueOf(a).multiply(BigInteger.valueOf(b)).divide(BigInteger.valueOf(c).multiply(BigInteger.valueOf(times)))
  return if (quotient.bitLength() < 64) quotient.toLong() else null
}

/** `Retry-After` in seconds (a decimal number) as milliseconds, at most an hour; null when absent or not one. */
internal fun parseRetryAfterMillis(value: String?): Long? {
  val text = value?.trim() ?: return null
  if (!RETRY_AFTER_SECONDS.matches(text)) return null
  val seconds = text.toDoubleOrNull() ?: return null
  return minOf(Math.round(seconds * 1000), 3_600_000L)
}

private val RETRY_AFTER_SECONDS = Regex("""\d{1,9}(\.\d{1,9})?""")

private val ISO_8601 = Regex("""(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?([Zz]|[+-]\d{2}:\d{2})""")

/** An RFC 3339 timestamp (with or without fractions) as epoch milliseconds; null when it is not one. */
internal fun parseIso8601Millis(text: String): Long? {
  val match = ISO_8601.matchEntire(text) ?: return null
  val (year, month, day, hour, minute, second, fraction, zone) = match.destructured
  val m = month.toInt()
  val d = day.toInt()
  val h = hour.toInt()
  val min = minute.toInt()
  val s = second.toInt()
  if (m !in 1..12 || d !in 1..31 || h > 23 || min > 59 || s > 60) return null
  val offsetMinutes =
    if (zone.equals("Z", ignoreCase = true)) {
      0
    } else {
      val sign = if (zone[0] == '-') -1 else 1
      val oh = zone.substring(1, 3).toInt()
      val om = zone.substring(4, 6).toInt()
      if (oh > 23 || om > 59) return null
      sign * (oh * 60 + om)
    }
  val days = daysFromCivil(year.toLong(), m, d)
  val seconds = days * 86_400 + h * 3_600L + min * 60L + s - offsetMinutes * 60L
  val millis = if (fraction.isEmpty()) 0 else fraction.padEnd(3, '0').substring(0, 3).toLong()
  return seconds * 1000 + millis
}

/** Days since 1970-01-01 of a proleptic Gregorian date (H. Hinnant's algorithm). */
private fun daysFromCivil(year: Long, month: Int, day: Int): Long {
  val y = if (month <= 2) year - 1 else year
  val era = (if (y >= 0) y else y - 399) / 400
  val yoe = y - era * 400
  val mp = (month + 9) % 12
  val doy = (153 * mp + 2) / 5 + day - 1
  val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
  return era * 146_097 + doe - 719_468
}
