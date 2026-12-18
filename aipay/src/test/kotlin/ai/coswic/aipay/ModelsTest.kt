package ai.coswic.aipay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelsTest {
  @Test
  fun listsTheCatalogWithoutTheUsersToken() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, MODELS_JSON) })
    val models = makeClient(transport).models.list()
    assertEquals(listOf("fake/fake-mini", "fake/embed"), models.map { it.id })
    val chat = models[0]
    assertTrue(chat.isChat)
    assertTrue(chat.isAvailable)
    assertEquals("fake", chat.ownedBy)
    assertEquals("600000", chat.pricing.pricesPerMillionUUsd["out_tok"])
    assertEquals("reference_markup_v1", chat.pricing.pricingPolicy)
    assertEquals(1200, chat.pricing.markupBps)
    assertEquals(1024, chat.defaultMaxOutputTokens)
    assertEquals(4096, chat.hardMaxOutputTokens)
    assertEquals(true, chat.capabilities?.parameters?.tools)
    assertEquals(false, chat.capabilities?.parameters?.parallelToolCalls)
    assertEquals(listOf("text", "image"), chat.inputModalities)
    val embed = models[1]
    assertFalse(embed.isChat)
    assertFalse(embed.isAvailable)
    assertEquals("upstream_down", embed.availability?.reason)

    val request = transport.requests.first()
    assertEquals("GET", request.method)
    assertEquals("https://api.aipay.test/v1/models", request.url)
    assertNull(request.header("Authorization"), "the catalog is public: the user's token is never sent")
  }

  @Test
  fun cacheLastsThirtySecondsAtMost() = blocking {
    val clock = TestClock()
    val transport = MockTransport.of({ jsonResponse(200, MODELS_JSON) })
    val client = makeClient(transport, clock = clock)
    client.models.list()
    clock.advanceSeconds(29)
    client.models.list()
    assertEquals(1, transport.requests.size)
    clock.advanceSeconds(2)
    client.models.list()
    assertEquals(2, transport.requests.size)
  }

  @Test
  fun cacheEndsAtTheEarliestValidUntil() = blocking {
    val clock = TestClock(1_800_000_000_000L)
    // valid_until 10 seconds after the start: 2027-01-15T08:00:10Z.
    val validUntil = "2027-01-15T08:00:10Z"
    val catalog = MODELS_JSON.replace(""""currency":"USD","pricing_version":1""", """"currency":"USD","valid_until":"$validUntil","pricing_version":1""")
    val transport = MockTransport.of({ jsonResponse(200, catalog) })
    val client = makeClient(transport, clock = clock)
    assertEquals(validUntil, client.models.list()[0].pricing.validUntil)
    clock.advanceSeconds(9)
    client.models.list()
    assertEquals(1, transport.requests.size)
    clock.advanceSeconds(2)
    client.models.list()
    assertEquals(2, transport.requests.size)
  }

  @Test
  fun errorsAreTyped() = blocking {
    val transport = MockTransport.of({ errorResponse(503, "catalog_unavailable", details = """{"retryable":true}""") })
    val error = assertIs<ProviderError>(thrown { makeClient(transport).models.list() })
    assertNull(error.requestKeys)
    assertEquals(1, transport.requests.size, "models.list is not retried automatically")
  }

  @Test
  fun iso8601WithAndWithoutFractionsAndOffsets() {
    assertEquals(1_798_761_600_000L, parseIso8601Millis("2027-01-01T00:00:00Z"))
    assertEquals(1_798_761_600_500L, parseIso8601Millis("2027-01-01T00:00:00.500Z"))
    assertEquals(1_798_761_600_123L, parseIso8601Millis("2027-01-01T00:00:00.123456789Z"))
    assertEquals(1_798_761_600_000L, parseIso8601Millis("2027-01-01T08:00:00+08:00"))
    assertEquals(1_800_000_010_000L, parseIso8601Millis("2027-01-15T08:00:10Z"))
    assertEquals(951_782_400_000L, parseIso8601Millis("2000-02-29T00:00:00Z"))
    assertNull(parseIso8601Millis("tomorrow"))
    assertNull(parseIso8601Millis("2027-13-01T00:00:00Z"))
  }
}
