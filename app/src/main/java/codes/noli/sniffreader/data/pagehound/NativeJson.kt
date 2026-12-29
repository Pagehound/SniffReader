package codes.noli.sniffreader.data.pagehound

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException

/** Optional catalog display fields. Identity and revision fields must be checked on receipt. */
private fun JsonObject.value(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it == JsonNull }
fun JsonObject.str(key: String): String = value(key)?.content.orEmpty()
fun JsonObject.long(key: String): Long = value(key)?.longOrNull ?: 0L
fun JsonObject.num(key: String): Double = value(key)?.doubleOrNull?.takeIf { it.isFinite() } ?: 0.0
fun JsonObject.bool(key: String): Boolean = value(key)?.booleanOrNull == true
fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
fun JsonObject.objects(key: String): List<JsonObject> = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
fun JsonObject.strings(key: String): List<String> = (get(key) as? JsonArray)?.mapNotNull {
    (it as? JsonPrimitive)?.takeIf { it.isString }?.content
}.orEmpty()

class PagehoundError(val code: Int, message: String = when (code) {
    401 -> "Sign in to Pagehound again."
    403 -> "Pagehound has not granted this permission."
    404 -> "This item is no longer available."
    409 -> "This changed on Pagehound. Review both versions."
    429 -> "Pagehound is busy. Try again shortly."
    in 500..599 -> "Pagehound is unavailable. Try again later."
    else -> "Pagehound could not complete this request."
}) : IOException(message)

internal fun invalidReply(): Nothing = throw PagehoundError(0, "Pagehound sent an incomplete or incompatible response.")
internal fun JsonObject.text(key: String): String = value(key)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    ?: invalidReply()
internal fun JsonObject.integer(key: String): Long = value(key)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
    ?: invalidReply()
internal fun JsonObject.array(key: String): List<JsonObject> =
    (get(key) as? JsonArray)?.map { it as? JsonObject ?: invalidReply() } ?: invalidReply()

internal fun jsonObject(s: String): JsonObject = try {
    Json.parseToJsonElement(s) as? JsonObject ?: invalidReply()
} catch (_: IllegalArgumentException) {
    invalidReply()
}
