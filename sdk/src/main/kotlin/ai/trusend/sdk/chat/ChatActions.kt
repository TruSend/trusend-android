package ai.trusend.sdk.chat

import ai.trusend.sdk.AddToCartResult
import ai.trusend.sdk.CartItem
import ai.trusend.sdk.TruSend
import ai.trusend.sdk.cut
import ai.trusend.sdk.flag
import ai.trusend.sdk.rsocket.RSocketException
import ai.trusend.sdk.sync.CartAdd
import ai.trusend.sdk.sync.SyncEngine
import ai.trusend.sdk.sync.SyncException
import ai.trusend.sdk.text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** What the visitor does with messages, cards and forms. Every answer is dropped if the visitor has changed meanwhile. */
internal class ChatActions(private val session: ChatSession) {
    private val core get() = session.core
    private val feed get() = session.view.feed

    /** Runs [work] and then [done] with its result, if the visitor is still the same. */
    private fun <T> run(work: suspend () -> T, done: (T) -> Unit) {
        val epoch = core.visitorEpoch
        session.scope.launch {
            val result = work()
            if (epoch == core.visitorEpoch) done(result)
        }
    }

    // region Messages

    fun toggleReaction(emoji: String, message: ChatMessage) {
        val chatId = session.chatId ?: return
        val put = session.ownId !in message.reactions[emoji].orEmpty()
        val key = message.id to emoji
        session.localReactions[key] = put
        session.redraw()
        run({ attempt { session.core.call(if (put) "chat.reaction.add" else "chat.reaction.remove", "chatId" to chatId, "messageId" to message.id, "emoji" to emoji) } }) { reply ->
            if (reply == null && session.localReactions[key] == put) {
                session.localReactions -= key
                session.redraw()
            }
        }
    }

    /**
     * 👍: the issue is resolved. The first 👎 goes out as a message and AI answers again; the second in the same
     * discussion hands it to the team.
     */
    fun rateAnswer(message: ChatMessage, helpful: Boolean) {
        val (chatId, destination) = (session.chatId ?: return) to (session.destination ?: return)
        val discussion = feed.discussionId
        val key = AnswerVerdicts.key(chatId, discussion)
        val step = core.verdicts.rate(key, message.id, helpful) ?: return
        core.choicesChanged()
        if (step !is AnswerVerdicts.Step.Signal) {
            session.post(session.l10n.text("ai.answer.resolved.noText"), destination)
            return session.toBottom()
        }
        // ponytail: without the start of the discussion in the loaded window its number is unknown, and nothing is sent.
        if (discussion != null) signal(chatId, discussion, message.id, step.outcome) {
            core.verdicts.retract(key)
            core.choicesChanged()
        }
    }

    /** "Talk to a human": the same signal as the second 👎. The server takes it from there. */
    fun askForHuman() {
        signal(session.chatId ?: return, feed.discussionId ?: return, feed.answerToEscalateId ?: return, "HANDOFF") {
            session.notice = session.l10n.text("error.general")
        }
    }

    /** `score` is not sent: the visitor's rating is an opinion. */
    private fun signal(chatId: Long, discussion: Long, messageId: Long, outcome: String, onRefusal: () -> Unit) = run(
        { attempt { session.core.call("chat.resolution.signal", "chatId" to chatId, "discussionId" to discussion, "messageId" to messageId, "outcome" to outcome) } },
    ) { if (it == null) onRefusal() }

    fun openMedia(ids: List<Long>, index: Int, host: ChatHost) {
        val media = session.media
        if (media.opening != null) return
        media.opening = ids[index]
        run({
            try {
                // The tapped file first: without it there is nothing to open, whatever the rest of the album gives.
                val tapped = media.file(ids[index]) ?: return@run null
                if (media.info(ids[index])?.isImage != true || tapped.extension.lowercase() !in Images.EXTENSIONS) return@run listOf(tapped) to tapped
                ids.mapNotNull { id -> if (id == ids[index]) tapped else media.file(id)?.takeIf { media.info(id)?.isImage == true } } to tapped
            } finally {
                media.opening = null
            }
        }) { found ->
            if (found == null) return@run Unit.also { session.notice = session.l10n.text("message.downloadFailed") }
            val (files, tapped) = found
            val extension = tapped.extension.lowercase()
            when {
                extension in Images.EXTENSIONS -> session.sheet = Sheet.Photos(files, files.indexOf(tapped))
                // Only the types a visitor could send themselves are opened; a file the server names otherwise (HTML, SVG)
                // is offered to other apps.
                extension in UploadRules.openable -> host.view(tapped)
                else -> host.share(tapped)
            }
        }
    }

    // endregion
    // region Forms

    fun submitCard(message: ChatMessage, card: ActionCard, actionId: String) {
        val form = session.forms[cardKey(message, card)]
        val chatId = session.chatId ?: return
        if (form.isBusy || form.isDone || form.isBlocked || !card.acceptsInput || !form.check(card.fields)) return
        form.start()
        val values = JSONObject()
        for (field in card.fields) form.value(field.name).takeIf { it.isNotEmpty() }?.let { values.put(field.name, it) }
        run({ attempt { session.core.call("chat.card.submit", "chatId" to chatId, "messageId" to message.id, "cardId" to card.cardId, "actionId" to actionId, "values" to values) } }) { reply ->
            form.isBusy = false
            if (reply == null) {
                form.note = "error.general"
            } else if (reply.flag("accepted") || reply.flag("alreadySubmitted")) {
                form.isDone = true
            } else {
                val errors = reply.list("errors")
                val byField = errors.mapNotNull { error ->
                    error.shown("field")?.takeIf { name -> card.fields.any { it.name == name } }
                        ?.let { it to if (error.text("code") == "REQUIRED_FIELD") "prechat.error.required" else "error.validation" }
                }.toMap()
                form.refuse(byField)
                // An error without a field: the card no longer accepts an answer.
                if (byField.size < errors.size || byField.isEmpty()) {
                    form.isBlocked = true
                    form.note = "chat.card.unavailable"
                }
            }
        }
    }

    fun cardKey(message: ChatMessage, card: ActionCard): String = "card:${message.id}:${card.cardId}"

    fun tileKey(message: ChatMessage, product: ActionCard.Product): String = "cart:${message.id}:${product.productRef}:${product.variantId}"

    /** The app adds the product: the SDK does not know its cart. */
    fun addToCart(message: ChatMessage, product: ActionCard.Product) {
        val handler = TruSend.onAddToCart ?: return
        val (chatId, variantId) = (session.chatId ?: return) to (product.variantId ?: return)
        val tile = session.forms[tileKey(message, product)]
        if (tile.isBusy || tile.isDone) return
        tile.start()
        val item = CartItem(product.productRef, variantId, product.title, product.url, quantity = 1)
        val adding = core.addToCart(item, CartAdd(chatId, message.id, product.productRef, variantId), handler)
        run({ adding.await() }) { result ->
            tile.isBusy = false
            when (result) {
                AddToCartResult.Added -> tile.isDone = true
                is AddToCartResult.Failed -> tile.note = result.message?.trim()?.ifEmpty { null } ?: session.l10n.text("chat.products.addFailed")
            }
            session.announce(tile.note ?: "${session.l10n.text("chat.products.inCart")}: ${product.title}")
        }
    }

    fun submitPrechat() {
        val form = session.forms["prechat"]
        val fields = session.config.preChatFields
        val chatId = session.chatId ?: return run { form.note = "error.general" }
        if (form.isBusy || !form.check(fields)) return
        form.start()
        val answers = JSONArray(fields.filter { form.value(it.name).isNotEmpty() }.map { JSONObject().put("fieldId", it.name).put("value", form.value(it.name)) })
        run({ attempt { session.core.call("chat.prechat.submit", "chatId" to chatId, "answers" to answers) } }) { reply ->
            form.isBusy = false
            val rejected = reply?.list("errors").orEmpty().mapNotNull { error ->
                // Other codes are about the organization's settings: the visitor cannot fix them, the form is accepted.
                val key = if (error.text("code") == "OPTION_NOT_ALLOWED") "error.validation" else FormRules.correctable(error.text("code"))
                key?.let { error.shown("fieldId")?.to(it) }
            }.toMap()
            form.refuse(rejected)
            if (reply?.flag("accepted") != true) form.note = "error.general" else if (rejected.isEmpty()) core.answeredForms += "prechat:$chatId"
            session.redraw()
        }
    }

    /**
     * A trigger form: the answers are saved on the visitor's contact, then go to the team as one visitor message. An
     * empty optional form just leaves the screen.
     */
    fun submitCollect() {
        val opener = session.opener ?: return
        val form = session.forms["collect"]
        if (form.isBusy || !form.check(opener.fields)) return
        val text = ProactiveOpener.answer(opener.fields, form.values).cut(SyncEngine.MAX_TEXT)
        if (text.isEmpty()) return closeCollect()
        val destination = session.destination ?: return core.retry()
        val answers = ProactiveOpener.answers(opener.fields, form.values)
        form.start()
        run({ core.collect(opener.triggerId, destination, answers) }) { corrections ->
            form.isBusy = false
            // The cross, or another trigger, while the server was answering.
            if (session.opener !== opener || session.collectAnswered) return@run
            // The button repeats the same step: the server takes the same values twice.
            if (corrections == null) return@run Unit.also { form.note = "error.general" }
            form.refuse(corrections)
            if (corrections.isNotEmpty()) return@run
            session.post(text, destination, proactive = session.takeProactive())
            closeCollect()
        }
    }

    private fun closeCollect() {
        session.dismiss(ChatRow.Collect)
        session.toBottom()
    }

    // endregion
    // region A copy of the conversation

    var transcript by mutableStateOf(Transcript())
        private set
    private var transcriptOf: Long? = null
    private var transcriptJob: Job? = null

    fun clear() {
        transcriptJob?.cancel()
        transcriptOf = null
        transcript = Transcript()
    }

    /** The screen is back: the visitor may have confirmed the address in the mail app. */
    fun returned() {
        transcriptOf = null
        loadTranscript()
    }

    fun loadTranscript() {
        val discussion = feed.discussionId
        if (discussion == null || !session.config.offersTranscript || !feed.isClosed || transcriptOf == discussion || session.view.status != ai.trusend.sdk.rsocket.ConnectionSupervisor.Status.Open) return
        transcriptOf = discussion
        follow(discussion, first = true)
    }

    /** The server sends no events about the copy: while it is queued, the state is read every 5 s, at most a minute. */
    private fun follow(discussion: Long, first: Boolean) {
        transcriptJob?.cancel()
        transcriptJob = session.scope.launch {
            if (!first) delay(TRANSCRIPT_POLL)
            repeat(12) {
                val reply = attempt { session.core.call("sdk.discussion.transcript.preferences.get", "discussionId" to discussion) }
                if (feed.discussionId != discussion) return@launch
                if (reply != null) transcript = Transcript(reply.shown("status"), reply.shown("email"))
                if (!transcript.isQueued) return@launch
                delay(TRANSCRIPT_POLL)
            }
        }
    }

    fun requestTranscript() {
        val discussion = feed.discussionId ?: return
        val form = session.forms["transcript"]
        if (form.isBusy || (transcript.email == null && !form.check(listOf(EMAIL)))) return
        form.start()
        transcriptJob?.cancel() // a late answer to an earlier read must not replace the answer to the request
        // The same id on a retry: the server recognizes the request by it.
        val id = form.values.getOrPut("requestId") { UUID.randomUUID().toString() }
        val email = form.value(EMAIL.name).takeIf { transcript.email == null }
        run({
            try {
                val reply = session.core.call("sdk.discussion.transcript.request", "clientRequestId" to id, "discussionId" to discussion, "locale" to session.l10n.language, "email" to email)
                Transcript(reply.shown("status"), reply.shown("email")) to null
            } catch (refused: SyncException.Refused) {
                null to when (refused.code) {
                    "EMAIL_REQUIRED" -> "prechat.error.email"
                    "NO_PUBLIC_MESSAGES" -> "transcript.empty"
                    else -> "transcript.unavailable"
                }
            } catch (_: SyncException) {
                null to "transcript.failed"
            } catch (_: RSocketException) {
                null to "transcript.failed"
            }
        }) { (state, problem) ->
            form.isBusy = false
            form.note = problem
            if (state != null) {
                transcript = state
                form.values -= "requestId"
                if (state.isQueued) follow(discussion, first = false)
            }
        }
    }

    // endregion
    // region Rating of a conversation

    fun rate(discussion: Long, rating: Int) {
        val form = session.forms["rating:$discussion"]
        if (form.isBusy) return
        form.start()
        form.values["rating"] = "$rating"
        run({
            try {
                session.core.call("discussions.rate", "discussionId" to discussion, "rating" to rating)
                null
            } catch (refused: SyncException.Refused) {
                if (refused.code == "RATING_WINDOW_EXPIRED" || refused.code == "EDIT_WINDOW_CLOSED") "csat.expired" else "error.general"
            } catch (_: SyncException) {
                "error.general"
            } catch (_: RSocketException) {
                "error.general"
            }
        }) { problem ->
            form.isBusy = false
            form.note = problem
            if (problem != null) form.values -= "rating"
        }
    }

    fun commentRating(discussion: Long) {
        val form = session.forms["rating:$discussion"]
        val comment = form.value("comment").cut(2000)
        if (form.isBusy) return
        if (comment.isEmpty()) return run { form.isDone = true }
        form.start()
        run({ attempt { session.core.call("discussions.rate.comment", "discussionId" to discussion, "comment" to comment) } }) { reply ->
            form.isBusy = false
            form.isDone = reply != null
            if (reply == null) form.note = "error.general"
        }
    }

    // endregion

    companion object {
        private const val TRANSCRIPT_POLL = 5_000L

        /** The only field of the transcript card; the screen adds the label. */
        val EMAIL = Field("email", "", "EMAIL", required = true)
    }
}
