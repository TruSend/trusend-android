package ai.trusend.sdk.push

import ai.trusend.sdk.auth.Store

/** A TruSend notification, version 1. It comes as FCM `data`: there is no `notification` block, and every value is a string. */
internal sealed interface PushPayload {
    /**
     * A reply in a conversation.
     *
     * @property unread the unread count of this conversation and not the total.
     */
    data class Message(override val id: String, val chatId: Long, val unread: Int?, override val title: String, override val body: String) : Shown

    /** A test from the dashboard: there is no conversation behind it. */
    data class Test(override val id: String, override val title: String, override val body: String) : Shown

    /** Ours but unfamiliar: another `type` or `version`, a required field is missing. Nothing is done with it. */
    data object Unknown : PushPayload

    sealed interface Shown : PushPayload {
        val id: String
        val title: String
        val body: String
    }

    companion object {
        /** `null`: the notification is not ours, the app handles it. */
        fun from(data: Map<String, String>): PushPayload? {
            if (data["source"] != "TruSend") return null
            val id = data["notificationId"].orEmpty()
            if (data["version"] != "1" || id.isEmpty()) return Unknown
            val (title, body) = data["title"].orEmpty() to data["body"].orEmpty()
            return when (data["type"]) {
                "test" -> Test(id, title, body)
                "message" -> Message(id, data["chatId"]?.toLongOrNull() ?: return Unknown, data["unread"]?.toIntOrNull()?.takeIf { it >= 0 }, title, body)
                else -> Unknown
            }
        }
    }
}

/**
 * The latest `notificationId`s: delivery is not guaranteed to be single, and a repeat is neither shown nor counted. On
 * disk, since Android often starts the app for one notification and stops it before the next. The ids are random and
 * name nobody.
 */
internal class PushLedger(private val store: Store) {
    private val recent by lazy { ArrayDeque(store.get(KEY)?.split(',').orEmpty()) }

    /** `true`: this notification has not been seen before. */
    fun insert(id: String): Boolean {
        if (id in recent) return false
        recent += id
        while (recent.size > CAPACITY) recent.removeFirst()
        store.set(KEY, recent.joinToString(","))
        return true
    }

    companion object {
        const val CAPACITY = 50
        const val KEY = "push-seen"
    }
}
