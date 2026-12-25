package ai.coswic.aipay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientTest {
  // Request shape

  @Test
  fun sendsBearerGeneratedIdempotencyKeyAndNoReplayKeyByDefault() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, COMPLETION_JSON) })
    val completion = makeClient(transport).chat.completions.create(basicParams)
    assertEquals("chatcmpl_1", completion.id)
    assertEquals("hi", completion.choices.first().message.content)
    assertEquals("1234", completion.aipay.costUUsd)
    assertEquals("134", completion.aipay.breakdown?.platformFeeUUsd)

    val request = transport.requests.first()
    assertEquals("POST", request.method)
    assertEquals("https://api.aipay.test/v1/chat/completions", request.url)
    assertEquals("Bearer token-abc", request.header("Authorization"))
    assertEquals("application/json", request.header("Content-Type"))
    val key = assertNotNull(request.header("Idempotency-Key"))
    assertEquals(key, UUID.fromString(key).toString())
    assertNull(request.header("Replay-Key"), "Replay-Key is opt-in")
    assertEquals(json("""{"model":"fake/fake-mini","messages":[{"role":"user","content":"hello"}]}"""), request.json)
  }

  @Test
  fun baseUrlWithTrailingSlash() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, COMPLETION_JSON) })
    AIPayClient("https://api.aipay.test/", "t", transport = transport).chat.completions.create(basicParams)
    assertEquals("https://api.aipay.test/v1/chat/completions", transport.requests.first().url)
  }

  @Test
  fun insecureBaseUrlIsRefused() = blocking {
    for (base in listOf("http://api.aipay.test", "ftp://api.aipay.test", "api.aipay.test", "")) {
      assertFailsWith<IllegalArgumentException>(base) { AIPayClient(base, "t") }
    }
    val transport = MockTransport.of({ jsonResponse(200, COMPLETION_JSON) })
    AIPayClient("http://127.0.0.1:8787", "t", transport = transport).chat.completions.create(basicParams)
    AIPayClient("http://localhost:8787", "t", transport = transport).chat.completions.create(basicParams)
    assertEquals(2, transport.requests.size)
  }

  @Test
  fun autoReplayKeyGeneratesAStrongKey() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, COMPLETION_JSON) })
    makeClient(transport, options = AIPayClient.Options(autoReplayKey = true)).chat.completions.create(basicParams)
    val replayKey = assertNotNull(transport.requests.first().header("Replay-Key"))
    assertEquals(43, replayKey.length)
    assertTrue(replayKey.toSet().size >= 12)
  }

  @Test
  fun suppliedKeysAreSentAsGiven() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, COMPLETION_JSON) })
    val params = basicParams.copy(idempotencyKey = "my-key-1", replayKey = generateReplayKey())
    makeClient(transport).chat.completions.create(params)
    assertEquals("my-key-1", transport.requests.first().header("Idempotency-Key"))
    assertEquals(params.replayKey, transport.requests.first().header("Replay-Key"))
  }

  @Test
  fun withNewKeysSetsBothKeys() {
    val params = basicParams.withNewKeys(replayKey = true)
    assertNotNull(params.idempotencyKey)
    assertNotNull(params.replayKey)
    assertNull(basicParams.withNewKeys().replayKey)
  }

  @Test
  fun sendsEveryGivenFieldAndNothingElse() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, COMPLETION_JSON) })
    val params =
      ChatParams(
        model = "fake/fake-mini",
        messages =
          listOf(
            ChatMessage.user("Weather in Taipei?"),
            ChatMessage(
              ChatRole.ASSISTANT,
              ChatMessage.Content.Null,
              toolCalls = listOf(ChatToolCall("call_1", ChatToolCall.Function("get_weather", """{"city":"Taipei"}"""))),
              reasoning = "Need the tool.",
              reasoningDetails = listOf(ChatReasoningDetail(json("""{"type":"reasoning.text","text":"Need the tool.","index":0}"""))),
            ),
            ChatMessage.tool("call_1", """{"temp_c":24}"""),
          ),
        maxTokens = 64,
        logprobs = true,
        topLogprobs = 2,
        tools =
          listOf(
            ChatTool.function(
              "get_weather", "Current weather",
              json("""{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}"""),
            ),
          ),
        toolChoice = ChatToolChoice.Function("get_weather"),
        parallelToolCalls = false,
        responseFormat = ChatResponseFormat.JsonSchema("w", schema = json("""{"type":"object"}"""), strict = true),
        structuredOutputs = true,
        temperature = 0.2,
        seed = 7,
        stop = ChatStop.of("END", "STOP"),
      )
    makeClient(transport).chat.completions.create(params)

    val body = assertNotNull(transport.requests.first().json).jsonObject
    assertEquals(
      setOf(
        "model", "messages", "max_tokens", "temperature", "seed", "stop", "response_format", "structured_outputs",
        "tools", "tool_choice", "parallel_tool_calls", "logprobs", "top_logprobs",
      ),
      body.keys,
    )
    assertEquals(
      json(
        """[
          {"role":"user","content":"Weather in Taipei?"},
          {"role":"assistant","content":null,
           "tool_calls":[{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{\"city\":\"Taipei\"}"}}],
           "reasoning":"Need the tool.",
           "reasoning_details":[{"type":"reasoning.text","text":"Need the tool.","index":0}]},
          {"role":"tool","content":"{\"temp_c\":24}","tool_call_id":"call_1"}
        ]""",
      ),
      body["messages"],
    )
    assertEquals(
      json(
        """[{"type":"function","function":{"name":"get_weather","description":"Current weather",
           "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}]""",
      ),
      body["tools"],
    )
    assertEquals(json("""{"type":"function","function":{"name":"get_weather"}}"""), body["tool_choice"])
    assertEquals(json("""{"type":"json_schema","json_schema":{"name":"w","schema":{"type":"object"},"strict":true}}"""), body["response_format"])
    assertEquals(json("""["END","STOP"]"""), body["stop"])
    assertEquals(0.2, body["temperature"].doubleValue)
    assertEquals(7L, body["seed"].longValue)
    assertEquals(64, body["max_tokens"].intValue)
    assertNull(body["stream"])
  }

  @Test
  fun contentPartsAudioAndModalitiesWireShapes() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, COMPLETION_JSON) })
    val params =
      ChatParams(
        model = "fake/fake-mini",
        messages =
          listOf(
            ChatMessage.user(
              listOf(
                ChatContentPart.Text("What is in this picture?"),
                ChatContentPart.ImageUrl("data:image/png;base64,AAAA", detail = "low"),
                ChatContentPart.InputAudio("UklGRg==", "wav"),
                ChatContentPart.VideoUrl("data:video/mp4;base64,AAAAEGZ0eXBpc29tAAAAAA=="),
                ChatContentPart.File("data:application/pdf;base64,JVBERi0=", filename = "a.pdf"),
              ),
            ),
          ),
        modalities = listOf("text", "audio"),
        audio = ChatAudioOutputParams("alloy", "mp3"),
        stop = ChatStop.of("END"),
      )
    makeClient(transport).chat.completions.create(params)
    val body = assertNotNull(transport.requests.first().json)
    assertEquals(
      json(
        """[
          {"type":"text","text":"What is in this picture?"},
          {"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA","detail":"low"}},
          {"type":"input_audio","input_audio":{"data":"UklGRg==","format":"wav"}},
          {"type":"video_url","video_url":{"url":"data:video/mp4;base64,AAAAEGZ0eXBpc29tAAAAAA=="}},
          {"type":"file","file":{"filename":"a.pdf","file_data":"data:application/pdf;base64,JVBERi0="}}
        ]""",
      ),
      body["messages"].arrayValue?.first()["content"],
    )
    assertEquals(json("""["text","audio"]"""), body["modalities"])
    assertEquals(json("""{"voice":"alloy","format":"mp3"}"""), body["audio"])
    assertEquals(JsonPrimitive("END"), body["stop"])
  }

  @Test
  fun nonStreamingReplyPassesThroughToolCallsReasoningAndLogprobs() = blocking {
    val reply =
      """
      {"id":"c2","object":"chat.completion","model":"fake/fake-mini","choices":[{"index":0,
       "message":{"role":"assistant","content":null,"reasoning":"think","reasoning_details":[{"type":"reasoning.summary","summary":"s"}],
         "tool_calls":[{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{}"}}]},
       "logprobs":{"content":[{"token":"Hi","logprob":-0.1,"bytes":[72,105],"top_logprobs":[]}],"refusal":null},
       "finish_reason":"tool_calls"}],
       "usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3},"aipay":{"cost_uusd":"5"}}
      """
    val transport = MockTransport.of({ jsonResponse(200, reply) })
    val completion = makeClient(transport).chat.completions.create(basicParams)
    val choice = completion.choices.first()
    assertNull(choice.message.content)
    assertEquals("think", choice.message.reasoning)
    assertEquals("s", choice.message.reasoningDetails?.first()?.summary)
    assertEquals("get_weather", choice.message.toolCalls?.first()?.function?.name)
    assertEquals(listOf(72, 105), choice.logprobs?.content?.first()?.bytes)
    assertEquals("tool_calls", choice.finishReason)
    assertEquals(3, completion.usage.totalTokens)

    // The reply can be sent back as history.
    val history = ChatMessage.assistantReply(choice.message)
    assertEquals("call_1", history.toolCalls?.first()?.id)
    assertEquals("think", history.reasoning)
    assertNull(history.content)
    assertEquals(
      buildJsonObject {
        put("role", "assistant")
        put("tool_calls", json("""[{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{}"}}]"""))
        put("reasoning", "think")
        put("reasoning_details", json("""[{"type":"reasoning.summary","summary":"s"}]"""))
      },
      history.toJson(),
    )
  }

  // Automatic retries

  @Test
  fun retryableProviderErrorIsRetriedWithTheSameKeys() = blocking {
    val sleeps = SleepRecorder()
    val transport =
      MockTransport.of(
        { errorResponse(502, "provider_unavailable", details = """{"retryable":true}""") },
        { jsonResponse(200, COMPLETION_JSON) },
      )
    makeClient(transport, options = AIPayClient.Options(autoReplayKey = true), sleeps = sleeps).chat.completions.create(basicParams)
    assertEquals(2, transport.requests.size)
    assertEquals(transport.requests[0].header("Idempotency-Key"), transport.requests[1].header("Idempotency-Key"))
    assertEquals(transport.requests[0].header("Replay-Key"), transport.requests[1].header("Replay-Key"))
    assertTrue(transport.requests[0].body.contentEquals(transport.requests[1].body))
    assertEquals(listOf(250L), sleeps.millis)
  }

  @Test
  fun serviceOverloadedHonorsRetryAfter() = blocking {
    val sleeps = SleepRecorder()
    val transport =
      MockTransport.of(
        { errorResponse(503, "service_overloaded", details = """{"retryable":true}""", headers = mapOf("Retry-After" to "2")) },
        { jsonResponse(200, COMPLETION_JSON) },
      )
    makeClient(transport, sleeps = sleeps).chat.completions.create(basicParams)
    assertEquals(2, transport.requests.size)
    assertEquals(listOf(2000L), sleeps.millis)
  }

  @Test
  fun serviceUnavailableAndLedgerUnavailableAreRetried() = blocking {
    for (code in listOf("service_unavailable", "ledger_unavailable", "provider_timeout", "catalog_unavailable")) {
      val transport =
        MockTransport.of({ errorResponse(503, code, details = """{"retryable":true}""") }, { jsonResponse(200, COMPLETION_JSON) })
      makeClient(transport).chat.completions.create(basicParams)
      assertEquals(2, transport.requests.size, code)
    }
  }

  @Test
  fun rateLimitedIsRetriedWithItsOwnBackoffAndBackoffDoubles() = blocking {
    val sleeps = SleepRecorder()
    val transport =
      MockTransport.of(
        { errorResponse(429, "rate_limit_exceeded") },
        { errorResponse(429, "rate_limited") },
        { jsonResponse(200, COMPLETION_JSON) },
      )
    makeClient(transport, sleeps = sleeps).chat.completions.create(basicParams)
    assertEquals(3, transport.requests.size)
    assertEquals(listOf(1000L, 2000L), sleeps.millis)
  }

  @Test
  fun retriesStopAtMaxRetriesAndTheLastErrorKeepsTheKeys() = blocking {
    val transport = MockTransport.of({ errorResponse(502, "provider_unavailable", details = """{"retryable":true}""") })
    val error = assertIs<ProviderError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
    assertEquals(3, transport.requests.size, "one request and two retries")
    assertEquals(transport.requests[0].header("Idempotency-Key"), error.requestKeys?.idempotencyKey)
    assertEquals(error.requestKeys, requestKeysOf(error))
  }

  @Test
  fun maxRetriesZeroSendsOnce() = blocking {
    val transport = MockTransport.of({ errorResponse(429, "rate_limit_exceeded") })
    assertIs<RateLimitedError>(thrown { makeClient(transport, options = AIPayClient.Options(maxRetries = 0)).chat.completions.create(basicParams) })
    assertEquals(1, transport.requests.size)
  }

  @Test
  fun notRetriedWhenNotRetryableOrOutcomeUnknown() = blocking {
    val cases =
      listOf(
        Triple(502, "provider_unavailable", """{"retryable":false,"charged":false}"""),
        Triple(504, "provider_timeout", """{"outcome":"unknown","retryable":false}"""),
        Triple(502, "usage_unknown", """{"outcome":"unknown"}"""),
        Triple(503, "rate_limit_unavailable", "{}"),
        Triple(503, "pricing_stale", "{}"),
        Triple(503, "model_price_unavailable", """{"retryable":true}"""),
        Triple(502, "provider_error", """{"charged_uusd":"120"}"""),
      )
    for ((status, code, details) in cases) {
      val transport = MockTransport.of({ errorResponse(status, code, details = details) })
      val error = assertIs<AIPayApiError>(thrown { makeClient(transport).chat.completions.create(basicParams) }, code)
      assertEquals(1, transport.requests.size, code)
      assertEquals(code, error.code)
      assertEquals(status, error.status)
      assertNotNull(error.requestKeys, code)
    }
  }

  @Test
  fun unknownOutcomeErrorReadsAsSuch() = blocking {
    val transport = MockTransport.of({ errorResponse(502, "usage_unknown", details = """{"outcome":"unknown"}""") })
    val error = assertIs<ProviderError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
    assertTrue(error.outcomeUnknown)
    assertFalse(error.retryable)
    assertNull(error.charged)
  }

  @Test
  fun connectionFailureIsRetriedWithTheSameKeysThenSurfacesWithKeys() = blocking {
    val sleeps = SleepRecorder()
    val transport = MockTransport { _, _ -> throw NetworkLost() }
    val error = assertIs<AIPayTransportError>(thrown { makeClient(transport, sleeps = sleeps).chat.completions.create(basicParams) })
    assertEquals(AIPayTransportError.Phase.CONNECTION, error.phase)
    assertFalse(error.isCancellation)
    assertEquals(3, transport.requests.size)
    assertEquals(1, transport.requests.map { it.header("Idempotency-Key") }.toSet().size)
    assertEquals(transport.requests[0].header("Idempotency-Key"), error.requestKeys?.idempotencyKey)
    assertEquals(listOf(250L, 500L), sleeps.millis)
  }

  @Test
  fun cancelledCallIsNeverRetried() = blocking {
    val transport = MockTransport { _, _ -> throw CallCancelledException(java.io.IOException("Canceled")) }
    val error = assertIs<AIPayTransportError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
    assertTrue(error.isCancellation)
    assertEquals(1, transport.requests.size)
    assertNotNull(error.requestKeys)
  }

  @Test
  fun coroutineCancellationPropagatesAndStopsResending() = blocking {
    // The transport cancels the calling coroutine, as the user leaving the screen would.
    val transport = MockTransport { _, _ ->
      currentCoroutineContext().job.cancel()
      throw NetworkLost()
    }
    val call = async { makeClient(transport).chat.completions.create(basicParams) }
    assertIs<CancellationException>(thrown { call.await() })
    assertEquals(1, transport.requests.size)
  }

  @Test
  fun bodyFailureAfterSuccessIsNotRetried() = blocking {
    val transport =
      MockTransport.of({ FakeResponse(200, mapOf("Content-Type" to "application/json"), listOf("""{"id":""".toByteArray()), NetworkLost()) })
    val error = assertIs<AIPayTransportError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
    assertEquals(AIPayTransportError.Phase.RESPONSE, error.phase)
    assertEquals(200, error.status)
    assertNotNull(error.requestKeys)
    assertEquals(1, transport.requests.size)
  }

  @Test
  fun undecodableSuccessIsAResponseError() = blocking {
    for (body in listOf("not json", """{"id":"x","choices":[]}""")) {
      val transport = MockTransport.of({ jsonResponse(200, body) })
      val error = assertIs<AIPayTransportError>(thrown { makeClient(transport).chat.completions.create(basicParams) }, body)
      assertEquals(AIPayTransportError.Phase.RESPONSE, error.phase, body)
      assertEquals(1, transport.requests.size)
    }
  }

  // 401

  @Test
  fun unauthorizedRenewsOnceAndResendsTheSameKeys() = blocking {
    val tokens = FakeTokens()
    val transport = MockTransport.of({ errorResponse(401, "unauthorized") }, { jsonResponse(200, COMPLETION_JSON) })
    makeClient(transport, tokens = tokens).chat.completions.create(basicParams)
    assertEquals(1, tokens.refreshCount)
    assertEquals(2, transport.requests.size)
    assertEquals("Bearer token-abc", transport.requests[0].header("Authorization"))
    assertEquals("Bearer token-renewed-1", transport.requests[1].header("Authorization"))
    assertEquals(transport.requests[0].header("Idempotency-Key"), transport.requests[1].header("Idempotency-Key"))
  }

  @Test
  fun secondUnauthorizedIsThrown() = blocking {
    val tokens = FakeTokens()
    val transport = MockTransport.of({ errorResponse(401, "unauthorized") })
    val error = assertIs<AIPayApiError>(thrown { makeClient(transport, tokens = tokens).chat.completions.create(basicParams) })
    assertEquals(401, error.status)
    assertEquals(1, tokens.refreshCount)
    assertEquals(2, transport.requests.size)
  }

  @Test
  fun unauthorizedWithAFixedTokenIsThrownAtOnce() = blocking {
    val transport = MockTransport.of({ errorResponse(401, "unauthorized") })
    val error = assertIs<AIPayApiError>(thrown { AIPayClient("https://api.aipay.test", "t", transport = transport).chat.completions.create(basicParams) })
    assertEquals(401, error.status)
    assertEquals(1, transport.requests.size)
  }

  @Test
  fun renewalFailureAfterUnauthorizedKeepsTheKeys() = blocking {
    // The first attempt lost its connection (it may have run); the same-key resend got a 401 because the token
    // expired meanwhile, and renewing failed: the error must still carry the keys.
    val failures =
      listOf(
        AIPayTransportError(AIPayTransportError.Phase.CONNECTION, null, NetworkLost(), null),
        ConnectError(ConnectError.Kind.SIGN_IN_REQUIRED, "the session ended (the refresh token was rejected); sign in again"),
        java.io.IOException("token store unavailable"),
      )
    for (failure in failures) {
      val transport = MockTransport { _, index -> if (index == 0) throw NetworkLost() else errorResponse(401, "unauthorized") }
      val error = thrown { makeClient(transport, tokens = FailingRenewal(failure)).chat.completions.create(basicParams) }
      val keys = assertNotNull(requestKeysOf(error), failure.toString())
      assertEquals(transport.requests[0].header("Idempotency-Key"), keys.idempotencyKey)
      assertEquals(2, transport.requests.size)
      when (failure) {
        is ConnectError -> assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, assertIs<ConnectError>(error).kind)
        else -> assertEquals(AIPayTransportError.Phase.CONNECTION, assertIs<AIPayTransportError>(error).phase)
      }
    }
  }

  // Typed errors

  @Test
  fun errorEnvelopeMapsToTypedErrors() = blocking {
    val cases =
      listOf(
        Triple(402, "insufficient_balance", InsufficientBalanceError::class),
        Triple(422, "budget_exceeded", BudgetExceededError::class),
        Triple(403, "authorization_revoked", AuthorizationError::class),
        Triple(403, "authorization_paused", AuthorizationError::class),
        Triple(403, "authorization_circuit_broken", AuthorizationError::class),
        Triple(403, "app_pricing_changed", AuthorizationError::class),
        Triple(403, "consent_terms_changed", AuthorizationError::class),
        Triple(403, "platform_pricing_changed", AuthorizationError::class),
        Triple(409, "idempotency_conflict", IdempotencyConflictError::class),
        Triple(429, "rate_limit_exceeded", RateLimitedError::class),
        Triple(429, "rate_limited", RateLimitedError::class),
        Triple(502, "provider_unavailable", ProviderError::class),
        Triple(504, "provider_timeout", ProviderError::class),
        Triple(503, "catalog_unavailable", ProviderError::class),
        Triple(503, "service_overloaded", ProviderError::class),
        Triple(503, "service_unavailable", ProviderError::class),
        Triple(503, "ledger_unavailable", ProviderError::class),
        Triple(500, "usage_unknown", ProviderError::class),
        Triple(502, "provider_error", ProviderError::class),
        Triple(503, "pricing_stale", AIPayApiError::class),
        Triple(400, "invalid_request", AIPayApiError::class),
      )
    for ((status, code, type) in cases) {
      val transport = MockTransport.of({ errorResponse(status, code) })
      val error =
        assertIs<AIPayApiError>(
          thrown {
            makeClient(transport, options = AIPayClient.Options(maxRetries = 0, shrinkOnBudgetExceeded = false)).chat.completions.create(basicParams)
          },
          code,
        )
      assertEquals(type, error::class, code)
      assertEquals(code, error.code)
      assertEquals("$code message", error.message)
      assertEquals("req-e", error.requestId)
    }
  }

  @Test
  fun nonEnvelopeErrorBody() = blocking {
    val transport = MockTransport.of({ FakeResponse(500, emptyMap(), listOf("<html>oops</html>".toByteArray())) })
    val error = assertIs<AIPayApiError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
    assertEquals(AIPayApiError::class, error::class)
    assertEquals("unknown", error.code)
    assertEquals("HTTP 500", error.message)
    assertEquals(500, error.status)
  }

  @Test
  fun typedErrorFields() = blocking {
    suspend fun fail(response: () -> AIPayHttpResponse): Throwable =
      thrown { makeClient(MockTransport.of(response)).chat.completions.create(basicParams) }

    assertEquals(120_000L, assertIs<InsufficientBalanceError>(fail { errorResponse(402, "insufficient_balance", details = """{"shortfall_uusd":"120000"}""") }).shortfallUUsd)
    assertEquals("in_flight", assertIs<IdempotencyConflictError>(fail { errorResponse(409, "idempotency_conflict", details = """{"reason":"in_flight"}""") }).reason)
    assertEquals("unknown", assertIs<IdempotencyConflictError>(fail { errorResponse(409, "idempotency_conflict") }).reason)
    assertEquals(false, assertIs<ProviderError>(fail { errorResponse(502, "provider_error", details = """{"charged_uusd":"0"}""") }).charged)
    assertEquals(true, assertIs<ProviderError>(fail { errorResponse(502, "provider_error", details = """{"charged_uusd":"120"}""") }).charged)
    val snapshot = assertIs<AIPayApiError>(fail { errorResponse(409, "v5_snapshot_rejected", details = """{"reason":"v5_snapshot_rejected","retryable":false}""") })
    assertEquals("v5_snapshot_rejected", snapshot.reason)
    assertFalse(snapshot.retryable)
  }

  // 422 shrink

  /** The catalog, and a chat endpoint that answers 422 with [details] until max_tokens is [accepted]. */
  private fun budgetTransport(details: String, accepted: Int = 7125, catalog: String = MODELS_JSON): MockTransport =
    MockTransport { request, _ ->
      when {
        request.path == "/v1/models" -> jsonResponse(200, catalog)
        request.json["max_tokens"].intValue == accepted -> jsonResponse(200, COMPLETION_JSON)
        else -> errorResponse(422, "budget_exceeded", details = details)
      }
    }

  @Test
  fun serverTokenQuoteKeepsOptionsWithoutPriceLookup() = blocking {
    val transport = MockTransport { request, _ ->
      if (request.json["max_completion_tokens"].intValue == 37) jsonResponse(200, COMPLETION_JSON)
      else errorResponse(422, "budget_exceeded",
        details = """{"max_affordable_uusd":"4500","max_affordable_output_tokens":37}""")
    }
    val params = basicParams.copy(
      maxCompletionTokens = 8000, provider = ProviderOptions(requireParameters = false, zdr = true, dataCollection = "deny"),
      verbosity = "low", user = "unit", metadata = mapOf("sample" to "one"), store = false,
      promptCacheKey = "bucket", sessionId = "session", trace = buildJsonObject { put("example", true) },
      safetyIdentifier = "opaque", prediction = PredictionOptions("draft"), serviceTier = "default",
    )
    makeClient(transport).chat.completions.create(params)
    val chats = transport.requests("/v1/chat/completions")
    assertEquals(2, chats.size)
    assertTrue(transport.requests("/v1/models").isEmpty())
    val body = chats.last().json
    assertEquals(37, body["max_completion_tokens"].intValue)
    assertNull(body["max_tokens"])
    assertEquals(false, body["provider"]["require_parameters"].boolValue)
    assertEquals(true, body["provider"]["zdr"].boolValue)
    assertEquals("deny", body["provider"]["data_collection"].stringValue)
    assertEquals("low", body["verbosity"].stringValue)
    assertEquals("one", body["metadata"]["sample"].stringValue)
    assertEquals(false, body["store"].boolValue)
    assertEquals("unit", body["user"].stringValue)
    assertEquals("bucket", body["prompt_cache_key"].stringValue)
    assertEquals("session", body["session_id"].stringValue)
    assertEquals(true, body["trace"]["example"].boolValue)
    assertEquals("opaque", body["safety_identifier"].stringValue)
    assertEquals("draft", body["prediction"]["content"].stringValue)
    assertEquals("default", body["service_tier"].stringValue)
    assertNotEquals(chats.first().header("Idempotency-Key"), chats.last().header("Idempotency-Key"))
  }

  @Test
  fun wholePromptPricesRequireServerQuote() = blocking {
    val prices = """"input_price_tiers":[{"after_prompt_tokens":32000,"reference_prices_per_million_uusd":{"in_tok":"2500000","out_tok":"15000000"},"retail_prices_per_million_uusd":{"in_tok":"2800000","out_tok":"16800000"}}],"prices_per_million_uusd":"""
    val catalog = MODELS_JSON.replace("\"prices_per_million_uusd\":", prices)
    val transport = budgetTransport("""{"max_affordable_uusd":"4500"}""", catalog = catalog)
    val client = makeClient(transport)
    val tier = client.models.list().first().pricing.inputPriceTiers.single()
    assertEquals(32000, tier.afterPromptTokens)
    assertEquals("15000000", tier.referencePricesPerMillionUUsd["out_tok"])
    assertEquals("16800000", tier.retailPricesPerMillionUUsd["out_tok"])
    assertEquals(32000, AIPayReceipt.fromJson(json("""{"price_tier_after_prompt_tokens":32000}""")).priceTierAfterPromptTokens)
    assertEquals(0, AIPayReceipt.fromJson(json("""{"price_tier_after_prompt_tokens":0}""")).priceTierAfterPromptTokens)
    assertEquals(null, AIPayReceipt.fromJson(json("{}")).priceTierAfterPromptTokens)
    assertIs<BudgetExceededError>(thrown { client.chat.completions.create(basicParams.copy(maxTokens = 8000)) })
    assertEquals(1, transport.requests("/v1/chat/completions").size)
  }

  @Test
  fun fullInputReserveKeepsTheOriginalRequest() = blocking {
    for (details in listOf(
      """{"reason":"full_input_reserve","max_affordable_uusd":"4500"}""",
      """{"reason":"full_input_reserve","max_affordable_uusd":"4500","max_affordable_output_tokens":37}""",
    )) {
      val transport = budgetTransport(details)
      val error = assertIs<BudgetExceededError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
      assertEquals("full_input_reserve", error.reason)
      assertTrue(transport.requests("/v1/models").isEmpty())
      assertEquals(1, transport.requests("/v1/chat/completions").size)
    }
  }

  @Test
  fun outOfRangeTokenQuoteStopsWithoutAnEstimate() = blocking {
    val transport = budgetTransport("""{"max_affordable_output_tokens":5000000000,"max_affordable_uusd":"4500"}""")
    val error = assertIs<BudgetExceededError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
    assertEquals(null, error.maxAffordableOutputTokens)
    assertTrue(transport.requests("/v1/models").isEmpty())
    assertEquals(1, transport.requests("/v1/chat/completions").size)
  }

  @Test
  fun zeroTokenQuoteStopsWithoutAnEstimate() = blocking {
    val transport = budgetTransport("""{"max_affordable_output_tokens":0,"max_affordable_uusd":"4500"}""")
    val error = assertIs<BudgetExceededError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
    assertEquals(0, error.maxAffordableOutputTokens)
    assertTrue(transport.requests("/v1/models").isEmpty())
    assertEquals(1, transport.requests("/v1/chat/completions").size)
  }

  @Test
  fun budgetExceededShrinksMaxTokensAndRetriesOnceWithNewKeys() = blocking {
    val transport = budgetTransport("""{"which":"per_request","limit_uusd":"5000","max_affordable_uusd":"4500"}""")
    val completion =
      makeClient(transport, options = AIPayClient.Options(autoReplayKey = true))
        .chat.completions.create(basicParams.copy(maxTokens = 8000, temperature = 0.3))
    assertEquals("chatcmpl_1", completion.id)
    val chats = transport.requests("/v1/chat/completions")
    assertEquals(2, chats.size)
    // 4500 µUSD × 0.95 ÷ 0.6 µUSD per output token = 7125 (the listed price is already retail).
    assertEquals(7125, chats[1].json["max_tokens"].intValue)
    assertEquals(0.3, chats[1].json["temperature"].doubleValue)
    assertNotEquals(chats[0].header("Idempotency-Key"), chats[1].header("Idempotency-Key"))
    assertNotNull(chats[1].header("Replay-Key"))
    assertNotEquals(chats[0].header("Replay-Key"), chats[1].header("Replay-Key"))
    assertNull(transport.requests("/v1/models").first().header("Authorization"))
  }

  @Test
  fun budgetExceededWithoutMaxTokensUsesTheModelDefault() = blocking {
    // Default 1024 output tokens; 4500 µUSD affords 7125, which is not smaller: no shrink.
    val transport = budgetTransport("""{"which":"daily","max_affordable_uusd":"4500"}""")
    assertIs<BudgetExceededError>(thrown { makeClient(transport).chat.completions.create(basicParams) })
    assertEquals(1, transport.requests("/v1/chat/completions").size)

    // 300 µUSD affords 475 < 1024: shrinks to 475.
    val shrinking = budgetTransport("""{"which":"daily","max_affordable_uusd":"300"}""", accepted = 475)
    makeClient(shrinking).chat.completions.create(basicParams)
    val chats = shrinking.requests("/v1/chat/completions")
    assertEquals(2, chats.size)
    assertNull(chats[0].json["max_tokens"])
    assertEquals(475, chats[1].json["max_tokens"].intValue)
  }

  @Test
  fun budgetExceededIsThrownWhenShrinkingIsOffOrImpossible() = blocking {
    val off = budgetTransport("""{"which":"daily","limit_uusd":"2000000","max_affordable_uusd":"0"}""")
    val budget =
      assertIs<BudgetExceededError>(
        thrown { makeClient(off, options = AIPayClient.Options(shrinkOnBudgetExceeded = false)).chat.completions.create(basicParams) },
      )
    assertEquals("daily", budget.which)
    assertEquals(2_000_000L, budget.limitUUsd)
    assertEquals(0L, budget.maxAffordableUUsd)
    assertNotNull(budget.requestKeys)

    // Nothing affordable: thrown, no second chat request.
    val nothing = budgetTransport("""{"which":"monthly","max_affordable_uusd":"0"}""")
    assertIs<BudgetExceededError>(thrown { makeClient(nothing).chat.completions.create(basicParams) })
    assertEquals(1, nothing.requests("/v1/chat/completions").size)

    // A second 422 after the shrink is thrown (one shrink only).
    val twice = budgetTransport("""{"which":"daily","max_affordable_uusd":"300"}""", accepted = -1)
    assertIs<BudgetExceededError>(thrown { makeClient(twice).chat.completions.create(basicParams.copy(maxTokens = 2000)) })
    assertEquals(2, twice.requests("/v1/chat/completions").size)
  }

  @Test
  fun budgetShrinkNeedsAKnownPricingPolicy() = blocking {
    val transport =
      budgetTransport(
        """{"which":"daily","max_affordable_uusd":"300"}""", accepted = 475,
        catalog = MODELS_JSON.replace("reference_markup_v1", "future_policy_v9"),
      )
    assertIs<BudgetExceededError>(thrown { makeClient(transport).chat.completions.create(basicParams.copy(maxTokens = 2000)) })
    assertEquals(1, transport.requests("/v1/chat/completions").size)
  }

  @Test
  fun noBudgetShrinkAfterCancellation() = blocking {
    // The caller is cancelled while the 422 arrives: nothing more is sent.
    val transport =
      MockTransport { request, _ ->
        if (request.path == "/v1/models") return@MockTransport jsonResponse(200, MODELS_JSON)
        currentCoroutineContext().job.cancel()
        errorResponse(422, "budget_exceeded", details = """{"which":"daily","max_affordable_uusd":"300"}""")
      }
    val call = async { makeClient(transport).chat.completions.create(basicParams.copy(maxTokens = 2000)) }
    assertIs<CancellationException>(thrown { call.await() })
    assertEquals(1, transport.requests("/v1/chat/completions").size)
  }

  @Test
  fun mulDivIsExactAndOverflowSafe() {
    assertEquals(7125L, mulDiv(4500, 95L * 1_000_000, 600_000, 100))
    assertNull(mulDiv(Long.MAX_VALUE, 95_000_000, 1, 100))
    assertEquals(Long.MAX_VALUE - 1, mulDiv(Long.MAX_VALUE / 2, 2, 1))
    assertNull(mulDiv(1, 1, 0))
  }

  @Test
  fun retryAfterParsing() {
    assertEquals(3000L, parseRetryAfterMillis("3"))
    assertEquals(500L, parseRetryAfterMillis(" 0.5 "))
    assertEquals(3_600_000L, parseRetryAfterMillis("99999"))
    assertNull(parseRetryAfterMillis("Wed, 21 Oct 2026 07:28:00 GMT"))
    assertNull(parseRetryAfterMillis("-1"))
    assertNull(parseRetryAfterMillis(null))
    for (odd in listOf("2d", "2f", "0x10", "0x1p3", "1e3", "NaN", "Infinity", "", ".5", "5.")) {
      assertNull(parseRetryAfterMillis(odd), odd)
    }
  }

  // Secrets

  @Test
  fun secretsNeverAppearInToString() {
    val replayKey = generateReplayKey()
    val params = basicParams.copy(idempotencyKey = "idem-1", replayKey = replayKey)
    val request =
      AIPayHttpRequest(
        "POST", "https://api.aipay.test/v1/chat/completions",
        mapOf("Authorization" to "Bearer secret-access-token", "Replay-Key" to replayKey), "{}".toByteArray(),
      )
    val keys = RequestKeys("idem-1", replayKey)
    val error = errorFromEnvelope(402, json("""{"error":{"code":"insufficient_balance","message":"m","request_id":"r","details":{}}}"""), keys)
    for (text in listOf(params.toString(), request.toString(), keys.toString(), error.toString())) {
      assertFalse(text.contains(replayKey), text)
      assertFalse(text.contains("secret-access-token"), text)
    }
    assertTrue(params.toString().contains("idem-1"))
    assertTrue(keys.toString().contains("idem-1"))
  }
}
