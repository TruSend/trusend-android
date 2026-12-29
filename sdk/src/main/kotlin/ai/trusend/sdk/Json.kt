package ai.trusend.sdk

import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** `null`: not a JSON object. The parser is recursive, so an absurdly deep document ends in a stack overflow. */
internal fun parseObject(text: String): JSONObject? = try {
    JSONTokener(text).nextValue() as? JSONObject
} catch (_: JSONException) {
    null
} catch (_: StackOverflowError) {
    null
}

internal fun JSONObject.encoded(): ByteString = toString().encodeUtf8()

private const val MAX_WHOLE = 1L shl 53

/**
 * An identifier or a counter: a whole number from 0 to what JSON carries exactly. Anything else, a number in a string
 * included, reads as absent: the cursor arithmetic then has room and cannot overflow.
 */
internal fun Any?.asWhole(): Long? = when (this) {
    is Int -> toLong()
    is Long -> this
    else -> null
}?.takeIf { it in 0..MAX_WHOLE }

internal fun JSONObject.whole(key: String): Long? = opt(key).asWhole()

internal fun JSONObject.text(key: String): String? = opt(key) as? String

internal fun JSONObject.flag(key: String): Boolean = opt(key) == true

internal fun JSONObject.objects(key: String): List<JSONObject> = optJSONArray(key).items().filterIsInstance<JSONObject>()

/** The first [limit] UTF-16 units, the way the server counts; half of a surrogate pair is not left at the end. */
internal fun String.cut(limit: Int): String = take(limit).let { if (it.length < length && it.last().isHighSurrogate()) it.dropLast(1) else it }

internal fun JSONArray?.items(): List<Any?> = if (this == null) emptyList() else List(length(), ::opt)
