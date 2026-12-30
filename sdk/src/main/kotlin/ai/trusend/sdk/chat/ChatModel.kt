package ai.trusend.sdk.chat

import ai.trusend.sdk.UpdateEnvelope
import ai.trusend.sdk.cut
import ai.trusend.sdk.flag
import ai.trusend.sdk.objects
import ai.trusend.sdk.text
import ai.trusend.sdk.whole
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

// Feed model: chat log events turn into messages and rows. Nothing here touches Android.
// Unknown fields and types are skipped.

/**
 * Text for the screen. The values come from the wire, so they are bounded here, once for every reader: an empty text
 * reads as absent, a long one is cut at the longest the server contract allows (an AI answer, 32 768 characters).
 */
internal fun JSONObject.shown(key: String): String? = text(key)?.takeIf { it.isNotEmpty() }?.cut(32_768)

/** Objects for the screen, at most 200. */
internal fun JSONObject.list(key: String): List<JSONObject> = objects(key).take(200)

/** An `http` or `https` address in its canonical form, the one the browser will open. Anything else is not a link. */
internal fun String?.asWeb(): String? = this?.toHttpUrlOrNull()?.toString()

/** An ISO 8601 moment in ms. `java.time` is not on every supported Android, and the fraction has any length. */
internal fun String?.asDate(): Long? {
    val (day, zone) = Regex("""(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.\d+)?(Z|[+-]\d\d:?\d\d)""").matchEntire(this ?: return null)?.destructured ?: return null
    return try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT).parse(day + if (zone == "Z") "+0000" else zone.replace(":", ""))?.time
    } catch (_: ParseException) {
        null
    }
}

internal data class ChatMessage(
    val id: Long,
    val pts: Long,
    val senderId: Long,
    val isOwn: Boolean,
    /** Wall clock, ms. */
    val date: Long,
    val text: String,
    val senderName: String = "",
    /** `HUMAN`, `SUPPORT`, `AI_SYSTEM`, `SUPER_USER`: set by the server, AI label under Art. 50 AI Act. */
    val senderKind: String = "HUMAN",
    val avatarVersion: Long? = null,
    val mediaId: Long? = null,
    val reply: Reply? = null,
    val sources: List<Source> = emptyList(),
    val cards: List<ActionCard> = emptyList(),
    /** Visitor message that is a card result: which card it closed. */
    val submittedCardId: String? = null,
    val isEdited: Boolean = false,
    val editVersion: Long = 0,
    /** Emoji to who reacted. */
    val reactions: Map<String, Set<Long>> = emptyMap(),
    /** The id of the draft it was sent from. Only the sender's copy of the event carries it. */
    val clientMessageId: String? = null,
) {
    data class Reply(
        val messageId: Long, val senderId: Long, val senderName: String?, val text: String?, val mediaType: String?, val isDeleted: Boolean,
    )

    val isAi: Boolean get() = senderKind == "AI_SYSTEM"

    companion object {
        fun from(envelope: UpdateEnvelope, ownId: Long?): ChatMessage? {
            val fields = envelope.event
            if (envelope.type != "NEW_MESSAGE") return null
            val info = fields.optJSONObject("sender")
            val avatar = info?.optJSONObject("avatar")
            // Rich content of an AI turn: `SourceRef*`, `Text`, `ActionCard*`. An unknown block is silently skipped.
            val blocks = fields.list("content")
            val sender = fields.whole("senderId") ?: return null
            return ChatMessage(
                id = fields.whole("messageId") ?: return null,
                pts = envelope.pts ?: return null,
                senderId = sender,
                isOwn = sender == ownId,
                date = envelope.timestamp,
                text = fields.shown("text") ?: blocks.filter { it.text("type") == "Text" }.mapNotNull { it.shown("text") }.joinToString("\n\n"),
                senderName = listOfNotNull(info?.shown("firstName"), info?.shown("lastName")).joinToString(" "),
                senderKind = info?.shown("senderKind") ?: "HUMAN",
                avatarVersion = if (avatar?.flag("hasAvatar") == true) avatar.whole("version") ?: 0 else null,
                mediaId = fields.whole("mediaId"),
                reply = fields.optJSONObject("replyTo")?.let { reply ->
                    reply.whole("messageId")?.let {
                        Reply(it, reply.whole("senderId") ?: 0, reply.shown("senderName"), reply.shown("text"), reply.shown("mediaType"), reply.flag("isDeleted"))
                    }
                },
                sources = blocks.filter { it.text("type") == "SourceRef" }.mapNotNull(Source::from),
                cards = blocks.filter { it.text("type") == "ActionCard" }.mapNotNull(ActionCard::from),
                submittedCardId = fields.optJSONObject("metadata")?.shown("cardId"),
                clientMessageId = fields.shown("clientMessageId"),
            )
        }
    }
}

/** Answer source: knowledge base article or catalog product. */
internal data class Source(val title: LinkLabel.Name, val slug: String?, val url: String?, val isProduct: Boolean) {
    companion object {
        fun from(block: JSONObject): Source? {
            val url = block.shown("url").asWeb()
            return Source(LinkLabel.honest(block.shown("title") ?: return null, url), block.shown("slug"), url, block.text("kind") == "product")
        }
    }
}

internal data class ActionCard(
    val cardId: String,
    val title: String? = null,
    val body: String? = null,
    val fields: List<Field> = emptyList(),
    val buttons: List<Button> = emptyList(),
    val carousel: List<Slide> = emptyList(),
    /** `PRODUCTS`, `ORDER`, `ORDER_ACTION`, `TEAMMATE_QUESTION`, `ORDER_VERIFICATION` or an unknown string. */
    val kind: String? = null,
    /** `WAITING_CUSTOMER`, `WAITING_TEAMMATE`, `IN_PROGRESS`, `COMPLETED`, `DECLINED`, `EXPIRED`, `FAILED`. */
    val state: String? = null,
    val stateVersion: Long = 0,
    val expiresAt: Long? = null,
    val products: List<Product> = emptyList(),
    val order: Order? = null,
) {
    /** @property url an external link, not a submit. */
    data class Button(val actionId: String, val label: LinkLabel.Name, val url: String?)

    data class Slide(val title: String?, val body: String?, val imageUrl: String?, val buttons: List<Button>)

    data class Product(
        val productRef: String, val title: String, val imageUrl: String?, val price: String?, val currency: String?, val available: Boolean?,
        val variantId: String?, val variantTitle: String?, val url: String?,
    ) {
        /** The title on the screen: it is the link to the product. */
        val name = LinkLabel.honest(title, url)
    }

    data class Order(
        val number: String, val financialStatus: String?, val fulfillmentStatus: String?, val cancelled: Boolean,
        val items: List<Item>, val shipments: List<Shipment>, val totalPrice: String?, val currency: String?,
    ) {
        data class Item(val title: String, val variantTitle: String?, val quantity: Long?, val imageUrl: String?)

        data class Shipment(val status: String?, val carrier: String?, val trackingNumber: String?, val trackingUrl: String?, val estimatedDeliveryAt: Long?)
    }

    /** Unknown `kind` or `state`: the card stays, but without buttons and the state label. */
    val isUnderstood: Boolean get() = (kind == null || kind in KINDS) && (state == null || state in STATES)

    /** Buttons and fields work while the server waits for the visitor or there is no state at all. */
    val acceptsInput: Boolean get() = isUnderstood && (state == null || state == "WAITING_CUSTOMER")

    companion object {
        private val STATES = setOf("WAITING_CUSTOMER", "WAITING_TEAMMATE", "IN_PROGRESS", "COMPLETED", "DECLINED", "EXPIRED", "FAILED")
        private val KINDS = setOf("PRODUCTS", "ORDER", "ORDER_ACTION", "TEAMMATE_QUESTION", "ORDER_VERIFICATION")

        fun from(block: JSONObject): ActionCard? = block.shown("cardId")?.let { from(it, block) }

        private fun from(cardId: String, block: JSONObject) = ActionCard(
            cardId = cardId,
            title = block.shown("title"),
            body = block.shown("body"),
            fields = block.list("fields").mapNotNull(Field::from),
            buttons = buttons(block),
            carousel = block.list("carousel").map { Slide(it.shown("title"), it.shown("body"), it.shown("imageUrl").asWeb(), buttons(it)) },
            kind = block.shown("kind"),
            state = block.shown("state"),
            stateVersion = block.whole("stateVersion") ?: 0,
            expiresAt = block.shown("expiresAt").asDate(),
            products = block.list("products").mapNotNull { product ->
                Product(
                    product.shown("productRef") ?: return@mapNotNull null, product.shown("title") ?: return@mapNotNull null,
                    product.shown("imageUrl").asWeb(), product.shown("price"), product.shown("currency"), product.opt("available") as? Boolean,
                    product.shown("variantId"), product.shown("variantTitle"), product.shown("url").asWeb(),
                )
            },
            order = block.optJSONObject("order")?.let { order -> order.shown("number")?.let { order(it, order) } },
        )

        private fun buttons(holder: JSONObject): List<Button> = holder.list("buttons").mapNotNull { button ->
            // A button with `actor: TEAMMATE` is pressed by staff: the visitor is not shown it.
            if (button.text("actor") == "TEAMMATE") return@mapNotNull null
            val link = button.shown("url")
            // Any other link gets no button: without an address it would become an action and go to the server.
            if (link != null && link.asWeb() == null) return@mapNotNull null
            val action = button.shown("actionId") ?: return@mapNotNull null
            Button(action, LinkLabel.honest(button.shown("label") ?: return@mapNotNull null, link.asWeb()), link.asWeb())
        }

        private fun order(number: String, order: JSONObject) = Order(
            number = number,
            financialStatus = order.shown("financialStatus"),
            fulfillmentStatus = order.shown("fulfillmentStatus"),
            cancelled = order.flag("cancelled"),
            items = order.list("lineItems").mapNotNull { item ->
                item.shown("title")?.let { Order.Item(it, item.shown("variantTitle"), item.whole("quantity"), item.shown("imageUrl").asWeb()) }
            },
            shipments = order.list("shipments").map {
                Order.Shipment(it.shown("status"), it.shown("carrier"), it.shown("trackingNumber"), it.shown("trackingUrl").asWeb(), it.shown("estimatedDeliveryAt").asDate())
            },
            totalPrice = order.shown("totalPrice"),
            currency = order.shown("currency"),
        )
    }
}

/** A form field: an AI action card, the pre-chat form, a trigger form, an email. */
internal data class Field(
    val name: String,
    val label: String,
    /** `TEXT`, `TEXTAREA`, `EMAIL`, `PHONE`, `NUMBER`, `SELECT`, `CHECKBOX`; unknown is treated as `TEXT`. */
    val type: String,
    val required: Boolean,
    val options: List<Option> = emptyList(),
    val placeholder: String? = null,
) {
    /** The label is shown, the value is sent. */
    data class Option(val value: String, val label: String)

    companion object {
        fun from(field: JSONObject): Field? {
            val name = field.shown("name") ?: return null
            val options = field.list("options").mapNotNull { option -> option.shown("value")?.let { Option(it, option.shown("label") ?: it) } }
            return Field(name, field.shown("label") ?: name, field.shown("type") ?: "TEXT", field.flag("required"), options)
        }
    }
}

/** Feed row between messages: assignment, handoff to the team, return to AI, closing. */
internal data class SystemNote(val pts: Long, val date: Long, val kind: Kind) {
    sealed interface Kind {
        /** The name may be absent: then the feed knows it if the assignee has already written ([ChatFeed.senders]). */
        data class Assigned(val id: Long?, val name: String?) : Kind
        data object Handoff : Kind
        data object AiResumed : Kind

        /** The row says the same as the header. */
        data object Resolved : Kind
        data object Closed : Kind
    }
}

/** Conversation rating request and what became of it. */
internal data class RatingRequest(
    val discussionId: Long, val pts: Long, val date: Long, val expiresAt: Long?, val rating: Int? = null, val isExpired: Boolean = false,
)

/**
 * Everything the screen knows about a chat from its log.
 *
 * @param events in ascending pts order.
 */
internal class ChatFeed(events: List<UpdateEnvelope> = emptyList(), private val ownId: Long? = null) {
    enum class Ending { RESOLVED, CLOSED }

    data class Sender(val name: String, val avatarVersion: Long?)

    val messages = ArrayList<ChatMessage>()
    val notes = ArrayList<SystemNote>()
    val ratings = ArrayList<RatingRequest>()
    var pinnedMessageId: Long? = null
        private set

    /** Current discussion by the latest events: it is rated, and gets the "issue resolved" signal. */
    var discussionId: Long? = null
        private set

    /** Assignee of the current discussion; `null` means AI or the queue is answering. */
    var assigneeId: Long? = null
        private set

    /** There was a handoff to the team, and AI has not taken the conversation back since. */
    var handedOff = false
        private set

    /** How the current discussion ended; `null` means it is ongoing. A visitor message opens the next one. */
    var ending: Ending? = null
        private set

    /** Senders seen in the feed: for the typing line and system rows. */
    val senders = HashMap<Long, Sender>()

    private val index = HashMap<Long, Int>()

    /** pts from which the current discussion starts. */
    private var discussionStart = 0L

    init {
        events.forEach(::apply)
    }

    fun message(id: Long?): ChatMessage? = index[id]?.let(messages::get)

    private fun change(event: JSONObject, change: (ChatMessage) -> ChatMessage) {
        val at = index[event.whole("messageId")] ?: return
        messages[at] = change(messages[at])
    }

    private fun note(envelope: UpdateEnvelope, kind: SystemNote.Kind) {
        notes += SystemNote(envelope.pts ?: 0, envelope.timestamp, kind)
    }

    private fun apply(envelope: UpdateEnvelope) {
        val event = envelope.event
        when (envelope.type) {
            "NEW_MESSAGE" -> {
                val new = ChatMessage.from(envelope, ownId) ?: return
                if (new.id in index) return
                index[new.id] = messages.size
                messages += new
                senders[new.senderId] = Sender(new.senderName, new.avatarVersion)
            }
            "MESSAGE_EDITED" -> change(event) { message ->
                // A late edit does not bring back the old text.
                val version = event.whole("editVersion") ?: message.editVersion
                if (version < message.editVersion) return@change message
                message.copy(
                    text = event.shown("newText") ?: "", isEdited = true, editVersion = version,
                    mediaId = if (event.has("newMediaId")) event.whole("newMediaId") else message.mediaId,
                )
            }
            "MESSAGE_DELETED" -> {
                val id = event.whole("messageId")
                messages.removeAt(index[id] ?: return)
                index.clear()
                messages.forEachIndexed { at, message -> index[message.id] = at }
                if (pinnedMessageId == id) pinnedMessageId = null
            }
            "MESSAGE_REACTION_ADDED" -> {
                val user = event.whole("userId") ?: return
                // An emoji, not a text, and no more kinds than a row can show.
                val emoji = event.shown("emoji")?.takeIf { it.codePointCount(0, it.length) <= 8 } ?: return
                change(event) {
                    if (emoji !in it.reactions && it.reactions.size >= 30) it else it.copy(reactions = it.reactions + (emoji to it.reactions[emoji].orEmpty() + user))
                }
            }
            "MESSAGE_REACTION_REMOVED" -> {
                val user = event.whole("userId") ?: return
                val emoji = event.shown("emoji") ?: return
                change(event) {
                    val left = it.reactions[emoji].orEmpty() - user
                    it.copy(reactions = if (left.isEmpty()) it.reactions - emoji else it.reactions + (emoji to left))
                }
            }
            "MESSAGE_PINNED" -> pinnedMessageId = event.whole("messageId")
            "MESSAGE_UNPINNED" -> if (pinnedMessageId == event.whole("messageId")) pinnedMessageId = null
            "CARD_STATE_CHANGED" -> {
                val state = event.shown("state") ?: return
                val version = event.whole("stateVersion") ?: 0
                change(event) { message ->
                    message.copy(
                        cards = message.cards.map { card ->
                            if (card.cardId != event.text("cardId") || version < card.stateVersion) return@map card
                            card.copy(state = state, stateVersion = version, kind = event.shown("kind") ?: card.kind, expiresAt = event.shown("expiresAt").asDate())
                        },
                    )
                }
            }
            "DISCUSSION_CREATED" -> {
                discussionId = event.whole("discussionId")
                assigneeId = null
                handedOff = false
                ending = null
                discussionStart = envelope.pts ?: 0
            }
            "DISCUSSION_ASSIGNED", "DISCUSSION_REASSIGNED" -> {
                discussionId = event.whole("discussionId") ?: discussionId
                assigneeId = event.whole("assigneeId") ?: event.whole("newAssigneeId")
                val agent = event.optJSONObject("discussion")?.optJSONObject("assignee")
                val name = listOfNotNull(agent?.shown("firstName"), agent?.shown("lastName")).joinToString(" ")
                // The server also assigns an agent on their first reply: the event lands in the log below that reply. A
                // "connecting you with the team" row below a human's answer is untrue, so there is none.
                val answered = messages.any { it.senderId == assigneeId && it.pts > discussionStart }
                if (!answered) note(envelope, SystemNote.Kind.Assigned(assigneeId, name.ifEmpty { null }))
            }
            "DISCUSSION_HANDOFF" -> {
                discussionId = event.whole("discussionId") ?: discussionId
                handedOff = true
                assigneeId = event.whole("assigneeId") ?: assigneeId
                note(envelope, SystemNote.Kind.Handoff)
            }
            "DISCUSSION_AI_RESUMED" -> {
                handedOff = false
                assigneeId = null
                note(envelope, SystemNote.Kind.AiResumed)
            }
            "DISCUSSION_STATUS_CHANGED" -> {
                val status = event.text("newStatus")
                val ended = when (status) {
                    "RESOLVED" -> Ending.RESOLVED
                    "CLOSED", "AUTO_CLOSED" -> Ending.CLOSED
                    else -> null
                }
                // Closing a finished discussion again is not news: the chat may already be on the next one.
                if (ended != null && event.text("previousStatus") in ENDED) return
                discussionId = event.whole("discussionId") ?: discussionId
                if (ended != null) end(envelope, ended)
                ending = ended
            }
            "DISCUSSION_AUTO_CLOSED" -> {
                // The scheduler closes a resolved discussion after a week: the same repeated closing.
                if (event.text("reason") == "resolved_timeout") return
                discussionId = event.whole("discussionId") ?: discussionId
                end(envelope, Ending.CLOSED)
            }
            "DISCUSSION_RATING_REQUEST" -> {
                val id = event.whole("discussionId") ?: return
                discussionId = id
                // A rating is asked for a finished discussion: the log may have started after its status event.
                ending = ending ?: Ending.RESOLVED
                ratings.removeAll { it.discussionId == id }
                ratings += RatingRequest(id, envelope.pts ?: 0, envelope.timestamp, event.shown("expiresAt").asDate())
            }
            "DISCUSSION_RATED", "DISCUSSION_RATING_UPDATED" -> rating(event) { it.copy(rating = event.whole("rating")?.takeIf { value -> value in 1..5 }?.toInt()) }
            "DISCUSSION_RATING_EXPIRED" -> rating(event) { it.copy(isExpired = true) }
            else -> Unit // `SKIPPED` and anything unknown: pts advances, nothing to show
        }
    }

    private fun end(envelope: UpdateEnvelope, how: Ending) {
        if (ending == null) note(envelope, if (how == Ending.RESOLVED) SystemNote.Kind.Resolved else SystemNote.Kind.Closed)
        ending = how
    }

    private fun rating(event: JSONObject, change: (RatingRequest) -> RatingRequest) {
        val at = ratings.indexOfFirst { it.discussionId == event.whole("discussionId") }
        if (at >= 0) ratings[at] = change(ratings[at])
    }

    val isClosed: Boolean get() = ending != null

    /** A human is answering: an assignee is set or there was a handoff. */
    val teamIsAnswering: Boolean get() = assigneeId != null || handedOff

    /** AI answer that "Talk to a human" attaches to: the discussion is known and not finished. */
    val answerToEscalateId: Long? get() = if (isClosed || discussionId == null) null else messages.lastOrNull { it.isAi }?.id

    /**
     * AI answer under which 👍 and 👎 make sense: the last in the feed, without a pending card, while there is no agent
     * in the conversation and it is not finished (the server rejects a signal for a finished discussion). After a
     * visitor message there are no buttons: otherwise a question into a finished conversation would leave them under the
     * previous discussion's answer while the new one is unanswered.
     */
    val rateableAnswerId: Long?
        get() {
            val last = messages.lastOrNull()
            if (last == null || isClosed || teamIsAnswering || last.isOwn || !last.isAi) return null
            return last.id.takeUnless { last.cards.any { card -> card.acceptsInput && card.buttons.any { it.url == null } } }
        }

    private companion object {
        val ENDED = setOf("RESOLVED", "CLOSED", "AUTO_CLOSED")
    }
}

/** Live AI answer from `AI_STREAM_CHUNK`: not in the log, the finished message arrives as a separate `NEW_MESSAGE`. */
internal data class LiveAnswer(
    val answerId: String, val senderId: Long, val text: String = "", val sources: List<Source> = emptyList(), val phase: Phase = Phase.THINKING,
) {
    enum class Phase {
        /** `Started` arrived; the text is written but not shown. */
        THINKING,

        /** `Done`: the answer is recorded, waiting for its `NEW_MESSAGE`. */
        DONE,

        /** `Error` except `content_policy`. */
        FAILED,

        /** The same, and the platform will retry itself. */
        RETRYING,
    }

    companion object {
        /** Applies a frame. `null` means the answer is no longer on screen: policy withdrawal, handoff to a human. */
        fun apply(event: JSONObject, current: LiveAnswer?): LiveAnswer? {
            val block = event.optJSONObject("block") ?: return current
            val id = event.shown("answerId") ?: return current
            val fresh = LiveAnswer(id, event.whole("senderId") ?: 0)
            val answer = current?.takeIf { it.answerId == id }
            return when (block.text("type")) {
                "Started" -> fresh
                "SourceRef" -> (answer ?: fresh).let { found -> Source.from(block)?.let { found.copy(sources = (found.sources + it).take(200)) } ?: found }
                "TextDelta" -> (answer ?: fresh).let { it.copy(text = (it.text + (block.text("delta") ?: "")).cut(32_768)) }
                "Done" -> answer?.copy(phase = Phase.DONE)
                "Error" -> when {
                    // A policy withdrawal erases the answer; other errors are displayed.
                    block.text("code") == "content_policy" -> null
                    else -> (answer ?: fresh).copy(text = "", phase = if (block.flag("retryable")) Phase.RETRYING else Phase.FAILED)
                }
                "Handoff" -> null
                else -> current
            }
        }
    }
}
