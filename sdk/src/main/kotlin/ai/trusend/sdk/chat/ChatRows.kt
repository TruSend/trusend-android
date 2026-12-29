package ai.trusend.sdk.chat

import ai.trusend.sdk.sync.OutgoingMessage
import java.util.Calendar

/** Feed row with everything the log says about it. [key] stays the same while the row changes in place. */
internal sealed interface ChatRow {
    val key: String

    /** History loading at the top: indicator or "Retry". */
    data class Loader(val failed: Boolean) : ChatRow {
        override val key get() = "loader"
    }

    /** Start of the day by the device calendar. */
    data class Date(val day: Long) : ChatRow {
        override val key get() = "date:$day"
    }

    data object Unread : ChatRow {
        override val key get() = "unread"
    }

    /**
     * @property starts first of consecutive messages from one sender: the name is above it.
     * @property ends the last one: it has the avatar and time.
     * @property album this message and the files sent together with it.
     */
    data class Message(val message: ChatMessage, val starts: Boolean = true, val ends: Boolean = true, val album: List<ChatMessage> = listOf(message)) : ChatRow {
        // The sender's copy carries the id of the draft: the row stays the same row when the server accepts it.
        override val key get() = message.clientMessageId?.let { "own:$it" } ?: "message:${message.id}"
    }

    data class Outgoing(val draft: OutgoingMessage) : ChatRow {
        override val key get() = "own:${draft.id}"
    }

    data class Note(val note: SystemNote) : ChatRow {
        override val key get() = "note:${note.pts}"
    }

    data class Rating(val request: RatingRequest) : ChatRow {
        override val key get() = "rating:${request.discussionId}"
    }

    /** A trigger's proactive message at the start of a new conversation. */
    data class Opener(val text: String) : ChatRow {
        override val key get() = "opener"
    }

    data class Upload(val id: String) : ChatRow {
        override val key get() = "upload:$id"
    }

    /** Live AI answer. "Typing" turns into it without a jump: one key for both. */
    data class Stream(val answer: LiveAnswer) : ChatRow {
        override val key get() = "answer"
    }

    data object Typing : ChatRow {
        override val key get() = "answer"
    }

    /** Offer to translate the chat: at the end of the feed, before the form cards. */
    data object Translation : ChatRow {
        override val key get() = "translation"
    }

    data object Collect : ChatRow {
        override val key get() = "collect"
    }

    data object Prechat : ChatRow {
        override val key get() = "prechat"
    }

    data object Transcript : ChatRow {
        override val key get() = "transcript"
    }

    companion object {
        /** Messages from one sender closer than five minutes form one group, ms. */
        private const val GROUP_GAP = 5 * 60_000L

        /**
         * `media.group.send` creates one message per file; on screen it is one album.
         * ponytail: an album is recognized by adjacency: same sender, file without caption, no later than three seconds.
         * The event has no group marker; once it gets one, group by it.
         */
        private const val ALBUM_GAP = 3_000L

        /** Order of feed rows from the chat log and screen state. */
        fun list(
            feed: ChatFeed, outbox: List<OutgoingMessage> = emptyList(), uploads: List<String> = emptyList(), unreadAfter: Long? = null,
            loader: Loader? = null, opener: String? = null, stream: LiveAnswer? = null, isTyping: Boolean = false,
            forms: List<ChatRow> = emptyList(), calendar: Calendar = Calendar.getInstance(),
        ): List<ChatRow> {
            val rows = ArrayList<ChatRow>()
            if (loader != null) rows += loader
            var day = Long.MIN_VALUE
            var dividerPlaced = unreadAfter == null

            fun startDay(date: Long) {
                calendar.timeInMillis = date
                for (field in listOf(Calendar.HOUR_OF_DAY, Calendar.MINUTE, Calendar.SECOND, Calendar.MILLISECOND)) calendar.set(field, 0)
                // Only forward: times come from the server and from the device clock, and a step back over midnight would
                // repeat a day row.
                if (calendar.timeInMillis <= day) return
                day = calendar.timeInMillis
                rows += Date(day)
            }

            val others = (feed.notes.map { Triple(it.pts, it.date, Note(it)) } + feed.ratings.map { Triple(it.pts, it.date, Rating(it)) }).sortedBy { it.first }
            var next = 0
            fun othersBefore(pts: Long) {
                while (next < others.size && others[next].first < pts) {
                    startDay(others[next].second)
                    rows += others[next].third
                    next += 1
                }
            }
            for (message in feed.messages) {
                othersBefore(message.pts)
                startDay(message.date)
                if (!dividerPlaced && !message.isOwn && message.pts > (unreadAfter ?: 0)) {
                    rows += Unread
                    dividerPlaced = true
                }
                // Only a message right above continues the group: a day, a divider or a note ends it.
                val above = rows.lastOrNull() as? Message
                val last = above?.album?.last()
                if (above == null || last == null || last.senderId != message.senderId) {
                    rows += Message(message)
                } else if (last.mediaId != null && message.mediaId != null && message.text.isEmpty() && message.reply == null && message.date - last.date <= ALBUM_GAP) {
                    rows[rows.lastIndex] = above.copy(album = above.album + message)
                } else {
                    val continues = message.date - last.date < GROUP_GAP
                    if (continues) rows[rows.lastIndex] = above.copy(ends = false)
                    rows += Message(message, starts = !continues)
                }
            }
            othersBefore(Long.MAX_VALUE)

            if (opener != null) rows += Opener(opener)
            // Own messages in flight go after the log: the server will put them there too.
            outbox.firstOrNull()?.let { startDay(it.queuedAt) }
            outbox.mapTo(rows, ::Outgoing)
            uploads.mapTo(rows, ::Upload)
            if (stream != null) rows += Stream(stream) else if (isTyping) rows += Typing
            rows += forms
            // The feed comes from the wire, and a repeated key crashes the list: a duplicate is dropped.
            return rows.distinctBy { it.key }
        }
    }
}
