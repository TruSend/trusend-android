package ai.trusend.sdk

import org.json.JSONObject

/**
 * The envelope of an `updates` stream event.
 *
 * Only the spine is validated. An unknown [type] and new fields pass; a `chatId` or `pts` of the wrong type, or a
 * missing `timestamp`, `event` or `type`, and the envelope is dropped while the stream lives on.
 */
internal class UpdateEnvelope private constructor(
    val type: String,
    /** Absent for events outside a chat. */
    val chatId: Long?,
    /** Absent for ephemeral events: they are not caught up. */
    val pts: Long?,
    /** Server wall clock, ms. */
    val timestamp: Long,
    /** The event object: its other fields are read by whoever knows the type. Never modified. */
    val event: JSONObject,
) {
    override fun toString(): String = "$type chat=$chatId pts=$pts"

    companion object {
        fun parse(text: String): UpdateEnvelope? = parseObject(text)?.let(::from)

        fun from(json: JSONObject): UpdateEnvelope? {
            val timestamp = json.whole("timestamp") ?: return null
            val event = json.optJSONObject("event") ?: return null
            val type = event.text("type") ?: return null
            val (chatId, pts) = event.whole("chatId") to event.whole("pts")
            // Present but unreadable is corruption, not absence.
            if ((chatId == null && !event.isNull("chatId")) || (pts == null && !event.isNull("pts"))) return null
            return UpdateEnvelope(type, chatId, pts, timestamp, event)
        }
    }
}
