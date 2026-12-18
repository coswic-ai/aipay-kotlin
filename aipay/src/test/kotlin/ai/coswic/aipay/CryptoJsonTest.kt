package ai.coswic.aipay

import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CryptoJsonTest {
  @Test
  fun pkceChallengeMatchesRfc7636AppendixB() {
    assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", AIPayCrypto.codeChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
  }

  @Test
  fun base64UrlMatchesTheJdk() {
    assertEquals("-_-_", AIPayCrypto.base64Url(byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xBF.toByte())))
    assertEquals("YQ", AIPayCrypto.base64Url(byteArrayOf(0x61)))
    val encoder = Base64.getUrlEncoder().withoutPadding()
    for (size in 0..48) {
      val bytes = AIPayCrypto.randomBytes(size)
      assertEquals(encoder.encodeToString(bytes), AIPayCrypto.base64Url(bytes), "size $size")
    }
  }

  @Test
  fun randomValues() {
    val verifier = AIPayCrypto.randomBase64Url(32)
    assertEquals(43, verifier.length)
    assertTrue(verifier.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' })
    assertNotEquals(verifier, AIPayCrypto.randomBase64Url(32))

    val uuid = AIPayCrypto.randomUuid()
    assertEquals(uuid, UUID.fromString(uuid).toString())
    assertEquals(uuid.lowercase(), uuid)
    assertEquals('4', uuid[14], "version 4")
    assertTrue(uuid[19] in "89ab", "RFC 4122 variant")

    val replayKey = generateReplayKey()
    assertEquals(43, replayKey.length)
    assertTrue(replayKey.toSet().size >= 12)
  }

  @Test
  fun readsEveryKindOfJson() {
    val value = json("""{"a":null,"b":true,"c":1.5,"d":"x","e":[1,2],"f":{"g":0},"h":12345678901234,"i":1.0,"j":"7","k":1e3}""")
    assertTrue(value["a"].isNull)
    assertEquals(true, value["b"].boolValue)
    assertEquals(1.5, value["c"].doubleValue)
    assertNull(value["c"].longValue, "1.5 is not an integer")
    assertEquals("x", value["d"].stringValue)
    assertEquals(2, value["e"].arrayValue?.size)
    assertEquals(0, value["f"]["g"].intValue)
    assertEquals(12_345_678_901_234L, value["h"].longValue)
    assertNull(value["h"].intValue, "too big for an Int")
    assertEquals(1L, value["i"].longValue)
    assertNull(value["j"].longValue, "a string is not a number")
    assertEquals(1000L, value["k"].longValue)
    assertNull(value["missing"])
    assertNull(value["d"]["x"])
    assertNull(parseJson("{"))
  }

  @Test
  fun booleansAreNotNumbersAndNumbersAreNotStrings() {
    val items = json("[true,1,0,false]").arrayValue!!
    assertNull(items[0].longValue)
    assertNull(items[1].boolValue)
    assertNull(items[1].stringValue)
    assertEquals(false, items[3].boolValue)
  }

  @Test
  fun stringListsAndMaps() {
    assertEquals(listOf("a", "b"), json("""["a","b"]""").stringArray)
    assertNull(json("""["a",1]""").stringArray)
    assertEquals(mapOf("in_tok" to "1"), json("""{"in_tok":"1"}""").stringMap)
    assertNull(json("""{"in_tok":1}""").stringMap)
  }
}
