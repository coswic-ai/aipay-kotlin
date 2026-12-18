package ai.coswic.aipay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlin.math.abs
import kotlin.math.floor

/** Parses JSON text; null when it is not JSON. Numbers keep their exact text. */
internal fun parseJson(bytes: ByteArray): JsonElement? = parseJson(bytes.decodeToString())

internal fun parseJson(text: String): JsonElement? =
  try {
    Json.parseToJsonElement(text)
  } catch (e: Exception) {
    null
  }

internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)

internal val JsonElement?.objectValue: JsonObject? get() = this as? JsonObject

internal val JsonElement?.arrayValue: JsonArray? get() = this as? JsonArray

/** A JSON string (a number or boolean is not one). */
internal val JsonElement?.stringValue: String?
  get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal val JsonElement?.boolValue: Boolean?
  get() = (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.booleanOrNull

internal val JsonElement?.doubleValue: Double?
  get() =
    (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.content?.toDoubleOrNull()?.takeIf {
      it.isFinite()
    }

/** A whole number (`1.0` counts) that fits in a Long and is exact as a double; null otherwise. */
internal val JsonElement?.longValue: Long?
  get() {
    val primitive = (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull } ?: return null
    primitive.content.toLongOrNull()?.let { return it }
    val number = primitive.content.toDoubleOrNull() ?: return null
    if (!number.isFinite() || number != floor(number) || abs(number) > 9.007199254740992E15) return null
    return number.toLong()
  }

internal val JsonElement?.intValue: Int?
  get() = longValue?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

internal val JsonElement?.isNull: Boolean get() = this is JsonNull

/** A list of strings; null when absent or when any item is not a string. */
internal val JsonElement?.stringArray: List<String>?
  get() {
    val items = arrayValue ?: return null
    return items.map { it.stringValue ?: return null }
  }

/** An object of strings; null when absent or when any member is not a string. */
internal val JsonElement?.stringMap: Map<String, String>?
  get() {
    val members = objectValue ?: return null
    return members.mapValues { (_, value) -> value.stringValue ?: return null }
  }

internal fun isDigits(text: String): Boolean = text.isNotEmpty() && text.all { it in '0'..'9' }
