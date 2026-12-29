package ai.trusend.sdk.chat

import ai.trusend.sdk.UpdateEnvelope
import ai.trusend.sdk.sync.SyncEngine
import ai.trusend.sdk.text
import ai.trusend.sdk.whole
import org.json.JSONObject

/**
 * One of the visitor's conversations: the server's snapshot and what its log has learned since.
 *
 * @property text of the last message; `null` without one: an attachment, a card, or no message at all.
 * @property messageId the last message, `null` while nothing has been written.
 * @property isOwn the visitor wrote it.
 */
internal data class ConversationRow(
    val chatId: Long, val date: Long?, val unread: Int, val isResolved: Boolean, val isWaiting: Boolean,
    val text: String?, val messageId: Long?, val isOwn: Boolean, val hasMedia: Boolean,
) {
    val badge: String? get() = if (unread > 99) "99+" else if (unread > 0) "$unread" else null

    companion object {
        /**
         * @param snapshot a row of `chats.previews`; it is not updated live. `null`: the conversation is younger.
         * @param tail the chat log in ascending pts: a message or a discussion event there is newer than the snapshot.
         */
        fun from(chatId: Long, snapshot: JSONObject?, unread: Int, tail: List<UpdateEnvelope>, ownId: Long?): ConversationRow? {
            val last = snapshot?.optJSONObject("lastMessage")
            val date = last?.text("timestamp").asDate()
            val feed = ChatFeed(tail, ownId)
            val logged = feed.messages.lastOrNull()?.takeIf { it.id == last?.whole("messageId") || it.date >= (date ?: 0) }
            if (snapshot == null && logged == null) return null
            val isNew = logged != null && logged.id != last?.whole("messageId")
            return ConversationRow(
                chatId, if (isNew) logged?.date else date, unread,
                isResolved = if (isNew || feed.discussionId != null) feed.isClosed else snapshot?.text("dialogStatus") in setOf("RESOLVED", "CLOSED"),
                // Waiting for the team: a handoff that nobody has taken yet. Known only from the log.
                isWaiting = feed.handedOff && feed.assigneeId == null && !feed.isClosed,
                text = (if (logged != null) logged.text else last?.shown("text"))?.takeIf { it.isNotBlank() },
                messageId = logged?.id ?: last?.whole("messageId"),
                isOwn = logged?.isOwn ?: (last?.text("senderKind") == "HUMAN"),
                hasMedia = if (logged != null) logged.mediaId != null else last?.text("mediaType") != null,
            )
        }

        private val byAge = compareBy<ConversationRow>({ it.date ?: 0L }, { it.chatId })

        /** All of them: resolved ones below, newer above. Runs on the engine's dispatcher. */
        fun all(engine: SyncEngine): List<ConversationRow> {
            val snapshots = engine.previews.associate { it.chatId to it.json }
            return (snapshots.keys + engine.timelines.keys)
                .mapNotNull { from(it, snapshots[it], engine.unreadCount(it), engine.timelines[it]?.events.orEmpty(), engine.ownUserId) }
                .sortedWith(compareBy<ConversationRow> { it.isResolved }.then(byAge.reversed()))
        }

        /**
         * Which conversation the chat opens; `null` is a new one. An unread reply opens by itself, even resolved or old;
         * otherwise the latest one, if it is not resolved and either waits for the team or is less than a day old.
         */
        fun toContinue(rows: List<ConversationRow>, now: Long): Long? {
            rows.filter { it.unread > 0 }.maxWithOrNull(byAge)?.let { return it.chatId }
            val last = rows.maxWithOrNull(byAge)?.takeUnless { it.isResolved } ?: return null
            return last.chatId.takeIf { last.isWaiting || last.date == null || now - last.date < 24 * 3600_000L }
        }
    }
}
