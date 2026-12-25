package ai.coswic.aipay

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MediaTest {
  @Test
  fun namedDeveloperAndRefusalHistory() {
    val response = ChatCompletion.fromJson(json("""{"aipay":{},"choices":[{"message":{"role":"assistant","refusal":"no"}}]}"""))
    val params = ChatParams(model = "model", messages = listOf(
      ChatMessage.developer("task", name = "guide"), ChatMessage.assistantReply(response.choices.first().message),
      ChatMessage(ChatRole.USER, ChatMessage.Content.Text("why?"), name = "visitor"),
    ), reasoning = ReasoningOptions(summary = "concise"))
    val body = parseJson(chatRequestBody(params, false))
    val messages = body["messages"].arrayValue!!
    assertEquals(json("""{"role":"developer","name":"guide","content":"task"}"""), messages[0])
    assertEquals("no", messages[1]["refusal"].stringValue)
    assertEquals("visitor", messages[2]["name"].stringValue)
    assertEquals(json("""{"summary":"concise"}"""), body["reasoning"])
  }

  @Test
  fun exaSearchAndCatalog() {
    val options = WebSearchOptions(engine = "exa", mode = "auto", maxCharacters = 512, searchContextSize = "low", excludeDomains = listOf("example.org"))
    val params = ChatParams(model = "model", messages = emptyList(), webSearch = options.copy(maxUses = 1))
    val body = parseJson(chatRequestBody(params, false))
    assertEquals(json("""{"type":"web_search","parameters":{"engine":"exa","mode":"auto","max_uses":1,"max_characters":512,"search_context_size":"low","exclude_domains":["example.org"]}}"""), body["tools"].arrayValue!!.single())
    val native = assertNotNull(ModelCapabilities.fromJson(json("""{"web_search":{"engine":"native"}}""")))
    assertEquals(listOf("native"), native.webSearchEngines)
    assertNull(native.exaSearchPriceUsd())
    val caps = assertNotNull(ModelCapabilities.fromJson(json("""{"web_search":{"engine":"native","engines":["native","exa"],
      "exa":{"modes":{"auto":{"per_search_retail_usd":"0.007"},"deep":{"per_search_retail_usd":"0.012"}},
      "max_results_limit":10,"max_characters_limit":100000,"default_max_results":2,
      "default_max_characters":512,"max_input_tokens_per_round":4096}}}""")))
    assertEquals(listOf("native", "exa"), caps.webSearchEngines)
    assertNull(caps.exaSearchPriceUsd("unlisted"))
    assertEquals("0.007", caps.exaSearchPriceUsd())
    assertEquals("0.012", caps.exaSearchPriceUsd("deep"))
    assertEquals(10, caps.exaMaxResults)
    assertEquals(100000, caps.exaMaxCharacters)
    assertEquals(2, caps.exaDefaultMaxResults)
    assertEquals(512, caps.exaDefaultMaxCharacters)
    assertEquals(4096, caps.exaMaxInputTokensPerRound)
  }

  @Test
  fun webSearchAndOptionalDetails() {
    val params = ChatParams(model = "model", messages = emptyList(), tools = listOf(ChatTool.function("lookup")),
      webSearch = WebSearchOptions(maxUses = 2, allowedDomains = listOf("example.org")))
    val tools = parseJson(chatRequestBody(params, true))["tools"].arrayValue!!
    assertEquals("function", tools.first()["type"].stringValue)
    assertEquals(json("""{"type":"web_search","parameters":{"max_uses":2,"allowed_domains":["example.org"]}}"""), tools.last())
    val plugin = params.copy(webSearch = null, plugins = listOf(WebSearchPlugin(maxUses = 1)))
    assertEquals(json("""[{"id":"web","max_uses":1}]"""), parseJson(chatRequestBody(plugin, false))["plugins"])
    val old = ChatCompletion.fromJson(json("""{"aipay":{}}"""))
    assertNull(old.created)
    assertNull(old.usage.cachedTokens)
    assertNull(old.usage.reasoningTokens)
    val reply = ChatCompletion.fromJson(json("""{"aipay":{},"created":1788000000,
        "usage":{"prompt_tokens_details":{"cached_tokens":0,"cache_write_tokens":4},
        "completion_tokens_details":{"reasoning_tokens":1},"server_tool_use_details":{"web_search_requests":2}},
        "choices":[{"message":{"annotations":[{"type":"url_citation","url_citation":{"url":"https://example.org/"}}]}}]}"""))
    assertEquals(1788000000L, reply.usage.created)
    assertEquals(0L, reply.usage.cachedTokens)
    assertEquals(4L, reply.usage.cacheWriteTokens)
    assertEquals(1L, reply.usage.reasoningTokens)
    assertEquals(2L, reply.usage.webSearchRequests)
    assertEquals("https://example.org/", reply.choices.first().message.annotations?.first()?.url)
  }

  @Test
  fun encodesTheMaximumAudioOnAWorkerWithASingleRequestBuffer() = blocking {
    val caller = Thread.currentThread()
    val transport = MockTransport { request, _ ->
      assertNotEquals(caller, Thread.currentThread())
      val bytes = checkNotNull(request.body)
      assertEquals(true, bytes.size in 24_000_000..24_000_120)
      assertEquals("AAAAA\"}}", bytes.decodeToString(bytes.size - 8, bytes.size))
      jsonResponse(200, """{"model":"m","aipay":$RECEIPT_JSON,"text":"","usage":{"type":"duration","seconds":1}}""")
    }
    val bytes = ByteArray(18_000_000)
    val input = TranscriptionAudio(bytes, "wav")
    bytes[bytes.lastIndex] = 42
    makeClient(transport).audio.transcriptions.create("m", input)
    assertEquals(1, transport.requests.size)
    assertEquals(42, bytes.last().toInt())
  }

  @Test
  fun audioMetadataCannotInjectFieldsAndByteAndStringInputsHaveIdenticalBodies() = blocking {
    val transport = MockTransport.of(
      { jsonResponse(200, """{"model":"m","aipay":$RECEIPT_JSON,"text":"","usage":{"type":"duration","seconds":1}}""") },
    )
    val api = makeClient(transport).audio.transcriptions
    val format = "wav\", \"data\":\"fake"
    val prompt = "藍色\n\"}}"
    val input = TranscriptionAudio(byteArrayOf(1, 2), format)
    assertEquals("AQI=", input.data)
    api.create("m", input, prompt = prompt)
    api.create("m", TranscriptionAudio("AQI=", format), prompt = prompt)
    val first = transport.requests.first().json
    assertEquals(first, transport.requests.last().json)
    assertEquals(format, first["input_audio"]["format"].stringValue)
    assertEquals("AQI=", first["input_audio"]["data"].stringValue)
    assertEquals(prompt, first["prompt"].stringValue)
    assertFailsWith<IllegalArgumentException> { api.create("m", TranscriptionAudio("A===", "wav")) }
    assertEquals(2, transport.requests.size)
  }

  @Test
  fun chatOptionsAndAliasAfterShrink() = blocking {
    val transport = MockTransport.of(
      { errorResponse(422, "budget_exceeded", """{"max_affordable_uusd":"4500"}""") },
      { jsonResponse(200, MODELS_JSON) },
      { jsonResponse(200, COMPLETION_JSON) },
    )
    val params = basicParams.copy(
      messages = listOf(ChatMessage.user(listOf(
        ChatContentPart.Cached(ChatContentPart.Text("Hi"), "1h"),
        ChatContentPart.Cached(ChatContentPart.Text("next")),
      ))),
      maxCompletionTokens = 8000, n = 1, streamOptions = StreamOptions(true), usage = UsageOptions(false),
      reasoning = ReasoningOptions(effort = "low", exclude = true), reasoningEffort = "low", includeReasoning = false,
    )
    makeClient(transport).chat.completions.create(params)
    val first = transport.requests.first()
    val last = transport.requests.last()
    assertNotEquals(first.header("Idempotency-Key"), last.header("Idempotency-Key"))
    assertEquals(8000, first.json["max_completion_tokens"].intValue)
    assertNull(last.json["max_tokens"])
    assertEquals(7125, last.json["max_completion_tokens"].intValue)
    assertEquals(json("""{"effort":"low","exclude":true}"""), last.json["reasoning"])
    assertEquals("low", last.json["reasoning_effort"].stringValue)
    assertEquals(false, last.json["include_reasoning"].boolValue)
    assertEquals(1, last.json["n"].intValue)
    assertEquals(json("""[{"role":"user","content":[
      {"type":"text","text":"Hi","cache_control":{"type":"ephemeral","ttl":"1h"}},
      {"type":"text","text":"next","cache_control":{"type":"ephemeral"}}
    ]}]"""), last.json["messages"])
    assertFailsWith<IllegalArgumentException> {
      ChatContentPart.Cached(ChatContentPart.Cached(ChatContentPart.Text("Hi")))
    }
    assertEquals(false, last.json["usage"]["include"].boolValue)
    assertEquals(true, last.json["stream_options"]["include_usage"].boolValue)
  }

  @Test
  fun transcriptionAndReceiptOnlyReplay() = blocking {
    val replay = RECEIPT_JSON.replace("false", "true")
    val transport = MockTransport.of(
      { jsonResponse(200, """{"model":"m","aipay":$RECEIPT_JSON,"text":"","usage":{"type":"duration","seconds":1.125}}""") },
      { jsonResponse(200, """{"model":"m","aipay":$replay}""") },
    )
    val api = makeClient(transport).audio.transcriptions
    val input = TranscriptionAudio(byteArrayOf(1, 2), "wav")
    val result = api.create("m", input, "zh", "嗨", "verbose_json", provider = ProviderPrivacy.ZERO_DATA_RETENTION)
    assertEquals("", result.text)
    assertEquals(1.125, result.seconds)
    assertEquals("1234", result.aipay.costUUsd)
    val req = transport.requests.first()
    assertEquals("/v1/audio/transcriptions", req.path)
    assertEquals("Bearer token-abc", req.header("Authorization"))
    assertNull(req.header("Replay-Key"))
    assertEquals(
      json("""{"model":"m","input_audio":{"format":"wav","data":"AQI="},"language":"zh","prompt":"嗨","response_format":"verbose_json","provider":{"zdr":true}}"""),
      req.json,
    )
    val second = api.create("m", input, "zh", "嗨", "verbose_json", idempotencyKey = result.requestKeys.idempotencyKey, provider = ProviderPrivacy.ZERO_DATA_RETENTION)
    assertNull(second.text)
    assertEquals(true, second.aipay.replayed)
    assertEquals(result.requestKeys, second.requestKeys)
  }

  @Test
  fun largeImageAndAggregateLimit() = blocking {
    for (extra in listOf("", """,{"b64_json":"AA==","media_type":"image/png"}""")) {
      val transport = MockTransport.of({
        val data = "A".repeat(16_777_216)
        jsonResponse(200, """{"model":"i","created":1,"data":[{"b64_json":"$data","media_type":"image/webp"}$extra],"aipay":$RECEIPT_JSON}""")
      })
      val api = makeClient(transport).images
      if (extra.isEmpty()) {
        assertEquals(16_777_216, api.generate("i", "sky", n = 2).data.single().b64Json.length)
      } else {
        val failure = assertFailsWith<AIPayTransportError> { api.generate("i", "sky", n = 2) }
        assertNotNull(requestKeysOf(failure)?.replayKey)
      }
      assertEquals(1, transport.requests.size)
    }
  }

  @Test
  fun embeddingWidthMayDifferOnlyWithAnExplicitIgnoredParameter() = blocking {
    val wide = """[{"object":"embedding","index":0,"embedding":"AACAPwAAAEA="}]"""
    val ignored = RECEIPT_JSON.dropLast(1) + ""","ignored_parameters":["dimensions"]}"""
    val transport = MockTransport.of(
      { jsonResponse(200, """{"model":"e","object":"list","data":$wide,"aipay":$ignored}""") },
      { jsonResponse(200, """{"model":"e","object":"list","data":$wide,"aipay":$RECEIPT_JSON}""") },
    )
    val api = makeClient(transport).embeddings
    val delivered = api.createBatch("e", listOf("a"), dimensions = 1)
    assertEquals(2, delivered.dimensions)
    assertEquals(listOf(1f, 2f), delivered.vectors.single().toList())
    val failure = assertFailsWith<AIPayTransportError> {
      api.createBatch("e", listOf("a"), dimensions = 1, idempotencyKey = "same")
    }
    assertEquals("same", requestKeysOf(failure)?.idempotencyKey)
    assertEquals(2, transport.requests.size)
  }

  @Test
  fun indexedVectorsWithGroupOrderAndReceiptOnlyReplay() = blocking {
    val replay = RECEIPT_JSON.replace("false", "true")
    val flat = """[{"object":"embedding","index":1,"embedding":"AAAAQA=="},{"object":"embedding","index":0,"embedding":"AACAPw=="}]"""
    val grouped = """[{"object":"embedding","index":2,"document_index":1,"embedding":"AABAQA=="},{"object":"embedding","index":0,"document_index":0,"embedding":"AACAPw=="},{"object":"embedding","index":1,"document_index":0,"embedding":"AAAAQA=="}]"""
    val transport = MockTransport.of(
      { jsonResponse(200, """{"model":"e","object":"list","data":$flat,"aipay":$RECEIPT_JSON}""") },
      { jsonResponse(200, """{"model":"e","object":"list","data":$grouped,"aipay":$RECEIPT_JSON}""") },
      { jsonResponse(200, """{"model":"e","object":"list","data":[],"aipay":$replay}""") },
    )
    val api = makeClient(transport).embeddings
    val batch = api.createBatch("e", listOf("a", "b"), dimensions = 1, inputType = "query")
    assertEquals(listOf(1f, 2f), batch.vectors.map { it.single() })
    assertEquals(1, batch.dimensions)
    assertEquals(json("""{"model":"e","input":["a","b"],"encoding_format":"base64","dimensions":1,"input_type":"query"}"""), transport.requests.first().json)
    val inputs = listOf(listOf("one", "two"), listOf("three"))
    val docs = api.createGrouped("e", inputs)
    assertEquals(listOf(listOf(1f, 2f), listOf(3f)), docs.documents.map { row -> row.map { it.single() } })
    assertEquals(json("""{"model":"e","input":[["one","two"],["three"]],"input_type":"document","encoding_format":"base64"}"""), transport.requests.last().json)
    val receipt = api.createGrouped("e", inputs)
    assertTrue(receipt.documents.isEmpty())
    assertNull(receipt.dimensions)
    assertEquals(3, transport.requests.size)
    val row = assertNotNull(ModelInfo.fromJson(json("""{"id":"e","aipay":{"operation":"embeddings","embedding":{"dimensions":384,"dimensions_parameter":true,"batch":true,"contextual_documents":true,"max_batch_size_base64":512}}}""")))
    assertEquals(384, row.embeddingDimensions)
    assertTrue(row.supportsBatchEmbeddings)
    assertTrue(row.supportsGroupedEmbeddings)
    assertTrue(row.supportsEmbeddingDimensions)
    assertEquals(512, row.maxEmbeddingBatchSize)
  }

  @Test
  fun indexedVectorsRejectCorruptDataAndPreserveKeys() = blocking {
    val first = """{"object":"embedding","index":0,"document_index":0,"embedding":"AACAPw=="}"""
    for (rows in listOf(
      first, "$first,$first",
      """$first,{"object":"embedding","index":1,"document_index":0,"embedding":"AAAAQA=="}""",
      """$first,{"object":"embedding","index":1,"embedding":"AAAAQA=="}""",
      """$first,{"object":"embedding","index":1,"document_index":1,"embedding":"AACAfw=="}""",
      """$first,{"object":"embedding","index":1,"document_index":1,"embedding":"AAA="}""",
      """$first,{"object":"embedding","index":1,"document_index":1,"embedding":"AAAAQAAAAEA="}""",
      """$first,{"object":"embedding","index":2,"document_index":1,"embedding":"AAAAQA=="}""",
    )) {
      val transport = MockTransport.of(
        { jsonResponse(200, """{"model":"e","object":"list","data":[$rows],"aipay":$RECEIPT_JSON}""") },
      )
      val failure = assertFailsWith<AIPayTransportError> {
        makeClient(transport).embeddings.createGrouped("e", listOf(listOf("one"), listOf("two")), idempotencyKey = "same")
      }
      assertEquals("same", requestKeysOf(failure)?.idempotencyKey)
      assertEquals(1, transport.requests.size)
    }
  }

  @Test
  fun indexedVectorsLargeBatchUsesOnePost() = blocking {
    val encoded = Base64.encode(ByteArray(4096))
    val rows = (0 until 300).joinToString(",") {
      """{"object":"embedding","index":$it,"embedding":"$encoded"}"""
    }
    val transport = MockTransport.of(
      { jsonResponse(200, """{"model":"e","object":"list","data":[$rows],"aipay":$RECEIPT_JSON}""") },
    )
    val result = makeClient(transport).embeddings.createBatch("e", List(300) { "x" }, dimensions = 1024)
    assertEquals(300, result.vectors.size)
    assertEquals(1024, result.vectors.last().size)
    assertEquals(1, transport.requests.size)
  }

  @Test
  fun vectorAndImage() = blocking {
    val transport = MockTransport.of(
      { jsonResponse(200, """{"model":"e","object":"list","data":[{"object":"embedding","index":0,"embedding":[0.25,-1]}],"aipay":$RECEIPT_JSON}""") },
      { jsonResponse(200, """{"model":"i","created":1,"data":[{"b64_json":"AQI=","media_type":"image/png"}],"usage":{"image_count":1},"aipay":$RECEIPT_JSON}""") },
    )
    val client = makeClient(transport)
    val vector = client.embeddings.create("e", "abc", encodingFormat = "float", inputType = "query", provider = ProviderPrivacy.ZERO_DATA_RETENTION)
    assertEquals(listOf(0.25, -1.0), vector.data.first().embedding)
    assertEquals("/v1/embeddings", transport.requests.first().path)
    assertEquals(json("""{"model":"e","input":"abc","encoding_format":"float","input_type":"query","provider":{"zdr":true}}"""), transport.requests.first().json)
    assertNull(vector.requestKeys.replayKey)
    val image = client.images.generate("i", "sky", n = 2, aspectRatio = "1:1", outputFormat = "png", provider = ProviderPrivacy.ZERO_DATA_RETENTION)
    assertEquals("AQI=", image.data.first().b64Json)
    val request = transport.requests.last()
    assertEquals("/v1/images", request.path)
    assertEquals(json("""{"model":"i","prompt":"sky","n":2,"aspect_ratio":"1:1","output_format":"png","provider":{"zdr":true}}"""), request.json)
    val replay = assertNotNull(image.requestKeys.replayKey)
    assertEquals(replay, request.header("Replay-Key"))
    assertFalse(image.requestKeys.toString().contains(replay))
  }

  @Test
  fun noAutomaticRetryOrLossOfKeys() = blocking {
    val pending = errorResponse(502, "usage_unknown", """{"outcome":"unknown"}""")
    val invalid = jsonResponse(200, """{"model":"e","object":"list","data":[],"aipay":$RECEIPT_JSON}""")
    val transport = MockTransport.of({ pending }, { invalid }, { jsonResponse(200, "{}") })
    val client = makeClient(transport)
    val one = assertFailsWith<ProviderError> {
      client.audio.transcriptions.create("m", TranscriptionAudio("AQI=", "wav"), idempotencyKey = "one")
    }
    assertEquals("one", requestKeysOf(one)?.idempotencyKey)
    val two = assertFailsWith<AIPayTransportError> { client.embeddings.create("e", "a", idempotencyKey = "two") }
    assertEquals("two", requestKeysOf(two)?.idempotencyKey)
    val three = assertFailsWith<AIPayTransportError> { client.images.generate("i", "sky") }
    assertNotNull(requestKeysOf(three)?.replayKey)
    assertEquals(requestKeysOf(three)?.replayKey, transport.requests.last().header("Replay-Key"))
    assertEquals(3, transport.requests.size)
    assertEquals(true, pending.closed && invalid.closed)
  }
}
