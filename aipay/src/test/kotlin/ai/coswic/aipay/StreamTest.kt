package ai.coswic.aipay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamTest {
  private suspend fun stream(response: () -> AIPayHttpResponse): Pair<ChatStream, MockTransport> {
    val transport = MockTransport.of(response)
    return makeClient(transport).chat.completions.stream(basicParams) to transport
  }

  @Test
  fun deltasThenReceiptThenDone() = blocking {
    val (stream, transport) =
      stream {
        sseResponse(
          listOf(
            sseBody(
              chunkFrame("""{"role":"assistant","content":"Hel"}"""), chunkFrame("""{"content":"lo"}"""),
              receiptFrame(), "[DONE]",
            ),
          ),
        )
      }
    val (events, error) = collectAll(stream)
    assertNull(error)
    assertEquals(listOf("delta", "delta", "receipt"), events.map { it.kind })
    assertEquals("Hello", events.filterIsInstance<ChatStreamEvent.Delta>().joinToString("") { it.text })
    val receipt = assertIs<ChatStreamEvent.Receipt>(events.last())
    assertEquals(5, receipt.usage.totalTokens)
    assertEquals("1234", receipt.aipay.costUUsd)
    assertEquals("ue_1", receipt.aipay.usageEventId)
    assertEquals("stop", receipt.finishReason)

    val request = transport.requests.first()
    assertEquals(JsonPrimitive(true), request.json["stream"])
    assertEquals(request.header("Idempotency-Key"), stream.requestKeys.idempotencyKey)
  }

  @Test
  fun everyKindOfDeltaInFrameOrder() = blocking {
    val logprobs = """{"content":[{"token":"Hi","logprob":-0.1,"bytes":[72,105],"top_logprobs":[]}],"refusal":null}"""
    val (stream, _) =
      stream {
        sseResponse(
          listOf(
            sseBody(
              chunkFrame("""{"role":"assistant","reasoning":"think"}"""),
              chunkFrame("""{"reasoning_details":[{"type":"reasoning.summary","summary":"s","index":0}]}"""),
              chunkFrame("""{"content":"Hi"}""", logprobs = logprobs),
              chunkFrame("""{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{\"ci"}}]}"""),
              chunkFrame("""{"tool_calls":[{"index":0,"function":{"arguments":"ty\":\"Taipei\"}"}}]}"""),
              chunkFrame("""{"refusal":"no"}"""),
              chunkFrame("""{"audio":{"data":"AAA=","transcript":"hi"}}"""),
              chunkFrame("""{"content":"","reasoning":""}"""),
              receiptFrame(""""tool_calls""""),
              "[DONE]",
            ),
          ),
        )
      }
    val (events, error) = collectAll(stream)
    assertNull(error)
    assertEquals(
      listOf("reasoning", "reasoning", "delta", "logprobs", "tool_calls", "tool_calls", "refusal", "audio", "receipt"),
      events.map { it.kind },
    )
    val first = assertIs<ChatStreamEvent.Reasoning>(events[0])
    assertEquals("think", first.text)
    assertNull(first.details)
    val second = assertIs<ChatStreamEvent.Reasoning>(events[1])
    assertNull(second.text)
    assertEquals("s", second.details?.first()?.summary)
    assertEquals("Hi", assertIs<ChatStreamEvent.Logprobs>(events[3]).logprobs.content?.first()?.token)
    val arguments = events.filterIsInstance<ChatStreamEvent.ToolCalls>().joinToString("") { event -> event.toolCalls.mapNotNull { it.arguments }.joinToString("") }
    assertEquals(json("""{"city":"Taipei"}"""), json(arguments))
    val call = assertIs<ChatStreamEvent.ToolCalls>(events[4]).toolCalls.first()
    assertEquals("call_1", call.id)
    assertEquals("get_weather", call.functionName)
    assertEquals(ChatAudioDelta("AAA=", "hi"), assertIs<ChatStreamEvent.Audio>(events[7]).audio)
    assertEquals("tool_calls", assertIs<ChatStreamEvent.Receipt>(events.last()).finishReason)
  }

  @Test
  fun retainsActualLimitsAfterQuoteAndStreamLoss() = blocking {
    val transport = MockTransport { _, index ->
      if (index == 0) errorResponse(422, "budget_exceeded",
        details = """{"max_affordable_output_tokens":37}""")
      else sseResponse(listOf(sseBody("[DONE]")))
    }
    val response = makeClient(transport).chat.completions.stream(basicParams.copy(maxCompletionTokens = 8000))
    val (_, error) = collectAll(response)
    val keys = requireNotNull(requestKeysOf(requireNotNull(error)))
    assertEquals(transport.requests[1].header("Idempotency-Key"), keys.idempotencyKey)
    assertTrue(keys.idempotencyKey != transport.requests[0].header("Idempotency-Key"))
    assertEquals(SentOutputLimits(null, 37), keys.sentOutputLimits)
    assertEquals(response.requestKeys.sentOutputLimits, keys.sentOutputLimits)
    assertEquals(37, transport.requests[1].json["max_completion_tokens"].intValue)
  }

  @Test
  fun doneWithoutReceiptIsTruncated() = blocking {
    val (stream, _) = stream { sseResponse(listOf(sseBody(chunkFrame("""{"content":"partial"}"""), "[DONE]"))) }
    val (events, error) = collectAll(stream)
    assertEquals(listOf("delta"), events.map { it.kind })
    val truncated = assertIs<StreamTruncatedError>(error)
    assertEquals(stream.requestKeys, truncated.requestKeys)
    assertEquals(stream.requestKeys, requestKeysOf(truncated))
    assertEquals(SentOutputLimits(null, null), truncated.requestKeys.sentOutputLimits)
    assertNull(truncated.cause)
  }

  @Test
  fun endOfBodyWithoutReceiptIsTruncated() = blocking {
    val (stream, _) = stream { sseResponse(listOf(sseBody(chunkFrame("""{"content":"partial"}""")))) }
    assertIs<StreamTruncatedError>(collectAll(stream).second)
  }

  @Test
  fun transportFailureBeforeReceiptIsTruncatedWithTheCause() = blocking {
    val (stream, _) = stream { sseResponse(listOf(sseBody(chunkFrame("""{"content":"partial"}"""))), failure = NetworkLost()) }
    val (events, error) = collectAll(stream)
    assertEquals(1, events.size)
    val truncated = assertIs<StreamTruncatedError>(error)
    assertIs<NetworkLost>(truncated.cause)
    assertEquals(stream.requestKeys, truncated.requestKeys)
  }

  @Test
  fun transportFailureAfterReceiptEndsNormally() = blocking {
    val (stream, _) = stream { sseResponse(listOf(sseBody(chunkFrame("""{"content":"ok"}"""), receiptFrame())), failure = NetworkLost()) }
    val (events, error) = collectAll(stream)
    assertNull(error)
    assertEquals(listOf("delta", "receipt"), events.map { it.kind })
  }

  @Test
  fun framesAfterTheReceiptAreIgnored() = blocking {
    val (stream, _) = stream { sseResponse(listOf(sseBody(receiptFrame(), "{not json", chunkFrame("""{"content":"late"}"""), "[DONE]"))) }
    val (events, error) = collectAll(stream)
    assertNull(error)
    assertEquals(listOf("receipt"), events.map { it.kind })
  }

  @Test
  fun errorFrameThrowsTheTypedErrorWithKeys() = blocking {
    val errorFrame =
      """{"error":{"code":"usage_unknown","message":"settlement unknown","request_id":"req-s","details":{"outcome":"unknown","charged":false}}}"""
    val (stream, transport) = stream { sseResponse(listOf(sseBody(chunkFrame("""{"content":"Hi"}"""), errorFrame, "[DONE]"))) }
    val (events, error) = collectAll(stream)
    assertEquals(listOf("delta"), events.map { it.kind })
    val providerError = assertIs<ProviderError>(error)
    assertEquals(200, providerError.status)
    assertTrue(providerError.outcomeUnknown)
    assertEquals(false, providerError.charged)
    assertEquals("req-s", providerError.requestId)
    assertEquals(stream.requestKeys, providerError.requestKeys)
    assertEquals(1, transport.requests.size, "error frames are never retried")
  }

  @Test
  fun onlyATruthyErrorMakesAnErrorFrame() = blocking {
    // As the TypeScript SDK reads `error`: false, "", 0 and null are not errors; a non-empty string is.
    val falsy = listOf("false", "\"\"", "0", "null").map { chunkFrame("""{"content":"x"}""").replaceFirst("{", """{"error":$it,""") }
    val (stream, _) = stream { sseResponse(listOf(sseBody(*falsy.toTypedArray(), receiptFrame(), "[DONE]"))) }
    val (events, error) = collectAll(stream)
    assertNull(error)
    assertEquals(listOf("delta", "delta", "delta", "delta", "receipt"), events.map { it.kind })

    val (failing, _) = stream { sseResponse(listOf(sseBody("""{"error":"boom"}""", "[DONE]"))) }
    val thrownError = assertIs<AIPayApiError>(collectAll(failing).second)
    assertEquals("unknown", thrownError.code)
    assertEquals(failing.requestKeys, thrownError.requestKeys)
  }

  @Test
  fun malformedFrameIsProtocolCorruption() = blocking {
    val (stream, _) = stream { sseResponse(listOf(sseBody(chunkFrame("""{"content":"a"}"""), "{oops"))) }
    val (events, error) = collectAll(stream)
    assertEquals(1, events.size)
    assertTrue(assertIs<StreamTruncatedError>(error).message!!.contains("malformed SSE frame"))
  }

  @Test
  fun chunkBoundariesLineEndingsCommentsAndMultibyteText() = blocking {
    // The same stream cut into pieces of every size, with CRLF line endings, comments, other fields and a
    // multi-byte character split across chunks.
    val text =
      ": keep-alive\r\n\r\nevent: message\r\nid: 1\r\n" +
        "data: ${chunkFrame("""{"content":"台北"}""")}\r\n\r\n" +
        ": keep-alive\n\n" +
        "data:${chunkFrame("""{"content":" 😀"}""")}\r\r" +
        "data: ${receiptFrame()}\n\n" +
        "data: [DONE]\n\n"
    val bytes = text.toByteArray()
    for (size in listOf(1, 2, 3, 5, 7, 64, bytes.size)) {
      val pieces = (bytes.indices step size).map { bytes.copyOfRange(it, minOf(it + size, bytes.size)) }
      val transport = MockTransport.of({ FakeResponse(200, mapOf("content-type" to "text/event-stream"), pieces) })
      val (events, error) = collectAll(makeClient(transport).chat.completions.stream(basicParams))
      assertNull(error, "size $size")
      assertEquals("台北 😀", events.filterIsInstance<ChatStreamEvent.Delta>().joinToString("") { it.text }, "size $size")
      assertEquals("receipt", events.last().kind, "size $size")
    }
  }

  @Test
  fun multiLineDataJoinsWithNewline() {
    val frames = SseDataFrameParser().feed("data: {\"a\":\ndata: 1}\n\ndata\n\n".toByteArray())
    assertEquals(listOf("{\"a\":\n1}", ""), frames)
  }

  @Test
  fun oversizedEventIsTruncated() = blocking {
    val big = ByteArray(SseDataFrameParser.MAX_EVENT_BYTES + 10) { 0x61 }
    val transport = MockTransport.of({ FakeResponse(200, mapOf("content-type" to "text/event-stream"), listOf("data: ".toByteArray(), big)) })
    val (_, error) = collectAll(makeClient(transport).chat.completions.stream(basicParams))
    assertIs<SseDataFrameParser.EventTooLarge>(assertIs<StreamTruncatedError>(error).cause)
  }

  @Test
  fun settledResendReturnsOneOffJsonAsAReplayEvent() = blocking {
    val (stream, _) = stream { jsonResponse(200, COMPLETION_JSON) }
    val (events, error) = collectAll(stream)
    assertNull(error)
    assertEquals(listOf("replay"), events.map { it.kind })
    assertEquals("1234", assertIs<ChatStreamEvent.Replay>(events.first()).completion.aipay.costUUsd)
  }

  @Test
  fun errorsBeforeTheStreamOpensAreThrownByStream() = blocking {
    val transport = MockTransport.of({ errorResponse(402, "insufficient_balance", details = """{"shortfall_uusd":"5"}""") })
    val error = assertIs<InsufficientBalanceError>(thrown { makeClient(transport).chat.completions.stream(basicParams) })
    assertEquals(5L, error.shortfallUUsd)
    assertTrue(error.requestKeys != null)
  }

  @Test
  fun aStreamIsCollectedOnceAndClosesItsResponse() = blocking {
    val response = sseResponse(listOf(sseBody(chunkFrame("""{"content":"a"}"""), receiptFrame(), "[DONE]")))
    val stream = makeClient(MockTransport.of({ response })).chat.completions.stream(basicParams)
    assertEquals(3 - 1, stream.toList().size)
    assertTrue(response.closed)
    assertIs<IllegalStateException>(thrown { stream.toList() })
  }

  @Test
  fun stoppingEarlyClosesTheResponse() = blocking {
    val response = sseResponse(listOf(sseBody(chunkFrame("""{"content":"a"}"""), chunkFrame("""{"content":"b"}"""), receiptFrame())))
    val stream = makeClient(MockTransport.of({ response })).chat.completions.stream(basicParams)
    assertEquals("delta", stream.first().kind)
    assertTrue(response.closed)
  }

  @Test
  fun cancellingTheCollectorStopsReadingAndKeepsTheKeysOnTheStream() = blocking {
    val gate = CompletableDeferred<Unit>()
    val first = sseBody(chunkFrame("""{"content":"a"}""")).toByteArray()
    var sent = false
    val response =
      object : AIPayHttpResponse {
        @Volatile var closed = false
        override val status = 200

        override fun header(name: String) = if (name.equals("content-type", true)) "text/event-stream" else null

        override suspend fun read(): ByteArray? {
          if (!sent) {
            sent = true
            return first
          }
          gate.await() // never completes: the server is slow
          return null
        }

        override fun close() {
          closed = true
        }
      }
    val stream = makeClient(MockTransport.of({ response })).chat.completions.stream(basicParams)
    val events = ArrayList<ChatStreamEvent>()
    val collector = async { stream.take(5).collect { events.add(it) } }
    delay(100)
    collector.cancel()
    assertIs<CancellationException>(thrown { collector.await() })
    assertEquals(listOf("delta"), events.map { it.kind })
    assertTrue(response.closed)
    // The request may have run: its keys are on the stream for a same-key resend.
    assertTrue(stream.requestKeys.idempotencyKey.isNotEmpty())
  }
}
