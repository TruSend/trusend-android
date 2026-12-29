package ai.trusend.sdk.chat

import ai.trusend.sdk.Core
import ai.trusend.sdk.UpdateEnvelope
import ai.trusend.sdk.api.ConsentSource
import ai.trusend.sdk.flag
import ai.trusend.sdk.rsocket.ConnectionSupervisor.Status
import ai.trusend.sdk.rsocket.RSocketException
import ai.trusend.sdk.sync.Destination
import ai.trusend.sdk.sync.OutgoingMessage
import ai.trusend.sdk.sync.SyncEngine
import ai.trusend.sdk.sync.SyncException
import ai.trusend.sdk.triggers.ProactiveSend
import ai.trusend.sdk.triggers.Trigger
import ai.trusend.sdk.whole
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** What the screen draws, a new one on every change. */
internal class ChatView(
    val feed: ChatFeed = ChatFeed(),
    val rows: List<ChatRow> = emptyList(),
    val empty: EmptyFeed = EmptyFeed.LOADING,
    val status: Status = Status.Idle,
    val header: HeaderStatus = HeaderStatus.ONLINE,
    /** AI will answer the next message. */
    val aiAnswers: Boolean = false,
    /** Up to which pts own messages are delivered and read. */
    val delivered: Long = 0,
    val read: Long = 0,
    /** Something was asked of the visitor about storage: the row above the composer. */
    val asksConsent: Boolean = false,
    /** The visitor has answered it here, or earlier. */
    val consent: Boolean? = null,
    val translationIsOn: Boolean = false,
    val showsTranslationSwitch: Boolean = false,
    val showsOriginal: Boolean = false,
    val soundIsOn: Boolean = true,
    /** A reply waits in another conversation. */
    val hasUnreadElsewhere: Boolean = false,
)

/**
 * The chat screen without its views: which conversation is open, what is drawn, and what the visitor does. After a
 * rotation neither the text, nor an upload, nor a half-filled form is lost.
 *
 * @param files the folder for files of the conversation.
 * @param detect the language of a text as a BCP 47 tag, `null` if the system cannot tell.
 * @param start the conversation to open; `null`: the chat chooses it itself once the server has said which there are.
 * @param prefill a text for the field; it is not sent.
 */
internal class ChatSession(
    core: Core, texts: Texts, files: File, private val detect: suspend (String) -> String?, start: Destination? = null, prefill: String? = null,
) : ScreenSession(core, texts) {
    var view by mutableStateOf(ChatView())
        private set

    // region What the visitor has not sent yet

    val field = TextFieldState()
    var replyTo by mutableStateOf<ChatMessage?>(null)
    var pending by mutableStateOf<List<Attachment>>(emptyList())
        private set

    /** An error next to the composer. Lives until the next action there. */
    var notice by mutableStateOf<String?>(null)
    val forms = Forms()
    val media = MediaLinks(this, files)
    val actions = ChatActions(this)

    /** What lies over the chat. */
    var sheet by mutableStateOf<Sheet?>(null)

    /** The visitor wants to change the answer about storage. */
    var asksConsentAgain by mutableStateOf(false)

    // endregion
    // region The open conversation

    /** Where a new message goes. `null`: the server has not yet said which conversations there are. */
    var destination: Destination? = start
        private set
    var chatId: Long? = null
        private set
    private var snapshot = Snapshot()

    /** The window of history has been asked for since the conversation was opened. */
    private var opened = false
    private var firstLoad = false

    /** The conversation was created here: there is no history above. */
    private var startedHere = false
    private var loadingEarlier = false
    private var historyFailed = false
    private var unreadAfter: Long? = null
    private var isAwaitingUnread = true
    private var lastKnownPts = 0L

    // endregion
    // region The feed on screen

    val list = LazyListState()

    /** The person is at the end of the feed: new rows are followed. */
    var atBottom by mutableStateOf(true)

    /** New messages below what is on screen. */
    var newBelow by mutableIntStateOf(0)
        private set

    /** The feed has been drawn once: from here on new rows appear with motion. */
    var isSettled = false
        private set

    /** @property mark it blinks: the visitor asked for it. */
    class Target(val key: String, val mark: Boolean)

    /** A row to bring to the top of the feed. The screen takes the request off. */
    var target by mutableStateOf<Target?>(null)

    /** The fragment is in front of the person: only then is anything read. */
    var isActive by mutableStateOf(false)

    /** Long own messages opened by the visitor, or just sent. */
    var expanded by mutableStateOf<Set<Long>>(emptySet())
        private set

    /** What TalkBack says next. */
    var announcement by mutableStateOf("")
        private set

    fun announce(text: String) {
        announcement = text
    }

    // endregion

    /** A trigger's message or form. */
    var opener: ProactiveOpener? = null
        set(value) {
            field = value
            forms.remove("collect")
            collectAnswered = false
            openerIsEngaged = false
            redraw()
        }

    /** The form has been sent or closed. */
    var collectAnswered = false
        private set

    /** One trigger per opening of the chat, and none once the visitor has written. */
    private var openerIsChosen = false
    private var openerIsEngaged = false
    private var proactive: ProactiveSend? = null
    private var live: LiveAnswer? = null

    /** The last message when the live answer began: a newer one from the same sender replaces it. */
    private var liveBaseline = 0L

    /** `NEW_MESSAGE` did not come after `Done`: the text of the stream is shown instead. */
    var liveShown by mutableStateOf(false)
        private set
    private var liveTimer: Job? = null
    private val typing = LinkedHashMap<Long, Job>()
    private var awaitingSince: Long? = null
    private var awaitingTimer: Job? = null

    /** Reactions not confirmed by the log yet: message, emoji, put or taken off. */
    val localReactions = HashMap<Pair<Long, String>, Boolean>()
    private var offersTranslation = false
    private var foreignSample: String? = null
    private var epoch = core.visitorEpoch
    private var inputEpoch = core.inputEpoch
    private val ephemeral: (UpdateEnvelope) -> Unit = ::onEphemeral

    override fun onCleared() {
        stopTyping()
        core.ephemeral -= ephemeral
        super.onCleared()
    }

    override fun languageChanged() {
        core.translation.forgetTexts()
        offersTranslation = false
        foreignSample = null
    }

    override fun forgetVisitor() {
        epoch = core.visitorEpoch
        // Text typed between the two steps of a visitor change is the next person's.
        if (inputEpoch != core.inputEpoch) {
            inputEpoch = core.inputEpoch
            field.clearText()
            pending = emptyList()
            sheet = null
        }
        replyTo = null
        notice = null
        announcement = ""
        forms.clear()
        media.clear()
        actions.clear()
        typing.values.forEach { it.cancel() }
        typing.clear()
        typingJob?.cancel()
        typingJob = null
        dropLive()
        opener = null
        openerIsChosen = false
        proactive = null
        recent = null
        localReactions.clear()
        expanded = emptySet()
        offersTranslation = false
        foreignSample = null
        unreadAfter = null
        isAwaitingUnread = true
        lastKnownPts = 0
        readSent = 0
        dwell.reset()
        dwellTimer?.cancel()
        newBelow = 0
        awaitingSince = null
        loadingEarlier = false
        historyFailed = false
        isSettled = false
        atBottom = true
        target = null
        destination = null
        chatId = null
        opened = false
        firstLoad = false
        startedHere = false
        snapshot = Snapshot()
        redraw()
    }

    // region Reading the engine

    private class Snapshot(
        val destination: Destination? = null, val chatId: Long? = null, val feed: ChatFeed = ChatFeed(), val lastPts: Long = 0, val hasEvents: Boolean = false,
        val outbox: List<OutgoingMessage> = emptyList(), val isSynced: Boolean = false, val historyExhausted: Boolean = false,
        val readPts: Long = 0, val unread: Int = 0, val delivered: Long = 0, val read: Long = 0, val agentStatus: String? = null, val ownId: Long? = null,
        val unreadElsewhere: Boolean = false,
    )

    /** Runs on the engine's dispatcher. */
    private fun read(engine: SyncEngine, open: Destination?, now: Long): Snapshot = with(engine) {
        // A screen restored from its arguments may name a conversation of another visitor.
        val isForeign = isSynced && open is Destination.Chat && open.id !in timelines && previews.none { it.chatId == open.id }
        val destination = open.takeUnless { isForeign } ?: if (isSynced) choose(this, now) else null
        val chatId = destination?.let(::knownChat)
        val timeline = timelines[chatId]
        val events = timeline?.events.orEmpty()
        val feed = ChatFeed(events, ownUserId)
        Snapshot(
            destination, chatId, feed, lastPts = timeline?.localPts ?: 0, hasEvents = events.isNotEmpty(),
            outbox = outbox.filter { it.destination == destination || (chatId != null && it.chatId == chatId) },
            isSynced = isSynced, historyExhausted = timeline?.historyExhausted ?: false, readPts = readPts[chatId] ?: 0,
            unread = chatId?.let(::unreadCount) ?: 0, delivered = peerDelivered[chatId] ?: 0, read = peerRead[chatId] ?: 0,
            agentStatus = agentStatus[feed.assigneeId], ownId = ownUserId,
            unreadElsewhere = (previews.map { it.chatId } + timelines.keys).any { it != chatId && unreadCount(it) > 0 },
        )
    }

    private fun choose(engine: SyncEngine, now: Long): Destination {
        val rows = ConversationRow.all(engine)
        ConversationRow.toContinue(rows, now)?.let { return Destination.Chat(it) }
        return if (rows.isEmpty()) Destination.First else Destination.New(UUID.randomUUID().toString())
    }

    override suspend fun update() {
        val (open, now) = destination to core.clock.now()
        // Without an answer the visitor is changing: the end of it brings another event.
        val found = core.read { read(this, open, now) }
        if (found == null) redraw() else apply(found)
    }

    private fun apply(new: Snapshot) {
        if (new.destination != null && new.destination != destination) moveDraft(new.destination)
        if (chatId == null && new.chatId != null) {
            startedHere = destination !is Destination.Chat
            chatId = new.chatId
        }
        snapshot = new
        if (new.chatId != null && new.isSynced && !opened) {
            opened = true
            loadWindow(new.chatId)
            core.hideNotifications(new.chatId)
        }
        if (isAwaitingUnread && new.hasEvents) {
            isAwaitingUnread = false
            // Everything in a conversation started here came before the visitor's eyes.
            unreadAfter = new.readPts.takeIf { new.unread > 0 && !startedHere }
        }
        val feed = new.feed
        live?.let { answer -> if (feed.messages.lastOrNull { it.senderId == answer.senderId }?.let { it.id > liveBaseline } == true) dropLive() }
        // The log is the truth: a reaction it already shows is no longer local.
        localReactions.entries.removeAll { (key, put) -> feed.message(key.first)?.let { (new.ownId in it.reactions[key.second].orEmpty()) == put } ?: true }

        val arrived = if (isSettled) feed.messages.takeLastWhile { it.pts > lastKnownPts } else emptyList()
        lastKnownPts = maxOf(lastKnownPts, new.lastPts)
        expanded = expanded + arrived.filter { it.isOwn }.map { it.id }
        // The server writes the trigger's message into the log before the first reply to it: the visitor has already seen it.
        val foreign = arrived.filter { !it.isOwn && (opener?.text == null || it.text != opener?.text) }
        if (!atBottom) newBelow += foreign.size
        redraw()
        foreign.lastOrNull()?.let {
            announce(l10n.text("aria.new_message_from", nameOf(it), Markdown.plain(textOf(it)).ifEmpty { l10n.text("reply.attachment") }))
            if (view.soundIsOn && isActive) Sound.RECEIVED.play()
        }
        considerTranslation()
        considerOpener()
        actions.loadTranscript()
    }

    /** What was typed before the conversation was known moves with it. */
    private fun moveDraft(found: Destination) {
        val typed = core.drafts.remove(slot)
        destination = found
        if (field.text.isEmpty()) core.drafts[slot]?.let(field::setTextAndPlaceCursorAtEnd) else if (typed != null) core.drafts[slot] = typed
    }

    /** Where the unfinished text waits: a conversation that does not exist yet has one place for all. */
    private val slot: Destination get() = destination as? Destination.Chat ?: Destination.First

    val isWindowLoaded: Boolean get() = chatId == null || firstLoad || snapshot.hasEvents || snapshot.historyExhausted

    private fun loadWindow(chatId: Long) {
        scope.launch {
            val started = epoch
            val loaded = attempt { core.ask { loadEarlier(chatId) } }
            if (started != epoch) return@launch
            // A drop in the middle: the next catch-up asks again. A refusal: "Retry" on the screen.
            if (loaded == null && !snapshot.isSynced) opened = false else firstLoad = true
            historyFailed = loaded == null && snapshot.isSynced
            reload()
        }
    }

    /** The feed is near its beginning, or "Retry" was tapped. */
    fun loadEarlier(again: Boolean = false) {
        val chatId = chatId ?: return
        if (loadingEarlier || snapshot.historyExhausted || !snapshot.isSynced || !isWindowLoaded || (historyFailed && !again)) return
        loadingEarlier = true
        historyFailed = false
        if (again) redraw()
        scope.launch {
            val started = epoch
            val loaded = attempt { core.ask { loadEarlier(chatId) } }
            if (started != epoch) return@launch
            loadingEarlier = false
            historyFailed = loaded == null && core.status == Status.Open
            reload()
        }
    }

    // endregion
    // region Drawing

    /** Puts the state into what the screen draws. */
    fun redraw() {
        val found = snapshot
        val feed = found.feed
        val aiAnswers = config.aiEnabled && !config.aiPaused && !feed.teamIsAnswering
        val lastIsOwn = found.outbox.lastOrNull()?.let { it.state !is OutgoingMessage.State.Failed } ?: (feed.messages.lastOrNull()?.isOwn == true)
        val awaits = AwaitedAnswer.isShown(awaitingSince, core.clock.elapsed(), aiAnswers, core.status == Status.Open, lastIsOwn)
        val hasMessages = feed.messages.isNotEmpty()
        val hasMore = (found.isSynced && !found.historyExhausted && !startedHere && hasMessages) || historyFailed
        val rows = ChatRow.list(
            feed, found.outbox, core.uploads.of(destination, chatId).map { it.id }, unreadAfter,
            loader = if (chatId != null && hasMore) ChatRow.Loader(historyFailed) else null,
            opener = opener?.text.takeIf { !hasMessages },
            stream = live, isTyping = (config.showTypingIndicator && typing.isNotEmpty()) || awaits,
            forms = listOfNotNull(ChatRow.Translation.takeIf { offersTranslation && core.translation.available && !core.translation.asked }) + formRows(feed, found.outbox),
        ).map(::withLocalReactions)
        val appended = rows.lastOrNull()?.key != view.rows.lastOrNull()?.key || rows.size > view.rows.size
        view = ChatView(
            feed, rows,
            empty = EmptyFeed.state(rows.isNotEmpty(), found.isSynced && isWindowLoaded, expectsHistory = destination == null || (chatId != null && !startedHere), core.status),
            status = core.status,
            hasUnreadElsewhere = found.unreadElsewhere,
            header = HeaderStatus.resolve(aiAnswers, config.showTypingIndicator && typing.isNotEmpty(), feed.ending, config.availability, found.agentStatus, config.alwaysOnline),
            aiAnswers = aiAnswers, delivered = found.delivered, read = found.read,
            asksConsent = config.consentBanner != null && core.consent != true, consent = core.consent,
            translationIsOn = core.translation.isOn, showsTranslationSwitch = core.translation.showsSwitch(offersTranslation),
            showsOriginal = core.translation.showsOriginal, soundIsOn = core.sound ?: config.soundEnabled,
        )
        // The list keeps the row under the finger in place; at the end of the feed it has to follow.
        if (atBottom && appended && rows.isNotEmpty()) list.requestScrollToItem(0)
        if (!isSettled && found.isSynced && isWindowLoaded) {
            isSettled = true
            if (rows.any { it == ChatRow.Unread }) target = Target(ChatRow.Unread.key, mark = false)
        }
        seen(seenKeys)
    }

    /** A quote or the pinned line was tapped. */
    fun jump(messageId: Long) {
        val row = view.rows.firstOrNull { row -> row is ChatRow.Message && row.album.any { it.id == messageId } } ?: return
        target = Target(row.key, mark = true)
    }

    private fun withLocalReactions(row: ChatRow): ChatRow {
        val own = snapshot.ownId
        if (row !is ChatRow.Message || own == null || localReactions.isEmpty()) return row
        val reactions = row.message.reactions.toMutableMap()
        for ((key, put) in localReactions) {
            if (key.first != row.message.id) continue
            val left = reactions[key.second].orEmpty().let { if (put) it + own else it - own }
            if (left.isEmpty()) reactions -= key.second else reactions[key.second] = left
        }
        return row.copy(message = row.message.copy(reactions = reactions))
    }

    private fun formRows(feed: ChatFeed, outbox: List<OutgoingMessage>): List<ChatRow> {
        if (opener?.fields?.isNotEmpty() == true && !collectAnswered) return listOf(ChatRow.Collect)
        // Nothing is asked of a person who has not written yet.
        if (feed.messages.none { it.isOwn } && outbox.isEmpty()) return emptyList()
        if (config.preChatFields.isNotEmpty() && !collectAnswered && "prechat:${chatId ?: 0}" !in core.answeredForms) return listOf(ChatRow.Prechat)
        val asksTranscript = config.offersTranscript && feed.isClosed && feed.discussionId != null && "transcript:${feed.discussionId}" !in core.answeredForms
        return if (asksTranscript) listOf(ChatRow.Transcript) else emptyList()
    }

    /** The cross of a form: the visitor is free not to answer. */
    fun dismiss(row: ChatRow) {
        when (row) {
            ChatRow.Collect -> collectAnswered = true
            ChatRow.Prechat -> core.answeredForms += "prechat:${chatId ?: 0}"
            ChatRow.Transcript -> core.answeredForms += "transcript:${snapshot.feed.discussionId}"
            ChatRow.Translation -> return answerTranslation(false)
            else -> return
        }
        redraw()
    }

    val ownId: Long? get() = snapshot.ownId

    /** The assistant is named by the SDK: in the message it has the server's own name for it. */
    fun nameOf(message: ChatMessage): String =
        if (message.isAi) l10n.text("agent.name.ai") else message.senderName.ifEmpty { l10n.text("agent.name.default") }

    fun nameOf(reply: ChatMessage.Reply): String =
        if (reply.senderId == ownId) l10n.text("reply.you") else snapshot.feed.message(reply.messageId)?.let(::nameOf) ?: reply.senderName ?: l10n.text("reply.unknown")

    fun textOf(message: ChatMessage): String = core.translation.shown(message.id) ?: message.text

    /** The team's language in the interface language is offered or shown under the last message of a group. */
    fun isTranslated(id: Long): Boolean = core.translation.isTranslated(id)

    /** Mark under an AI answer; `null` means no buttons. */
    fun verdictOf(message: ChatMessage): AnswerVerdicts.Mark? {
        val chatId = chatId
        if (!config.aiEnabled || chatId == null || message.id != view.feed.rateableAnswerId) return null
        return core.verdicts.mark(AnswerVerdicts.key(chatId, view.feed.discussionId), message.id)
    }

    fun toggleExpanded(id: Long) {
        expanded = if (id in expanded) expanded - id else expanded + id
    }

    // endregion
    // region Events without a log

    private fun onEphemeral(envelope: UpdateEnvelope) {
        val event = envelope.event
        if (envelope.chatId == null || envelope.chatId != chatId) return
        when (envelope.type) {
            "TYPING" -> {
                val user = event.whole("userId") ?: return
                if (user == ownId) return
                typing.remove(user)?.cancel()
                if (event.flag("isTyping")) typing[user] = scope.launch {
                    delay(TYPING_LIFE) // "stopped" may be lost on the way
                    typing -= user
                    redraw()
                }
            }
            "AI_STREAM_CHUNK" -> {
                val answer = LiveAnswer.apply(event, live)
                if (answer == null) return dropLive().also { redraw() }
                if (live?.answerId != answer.answerId) {
                    liveBaseline = snapshot.feed.messages.lastOrNull()?.id ?: 0
                    liveShown = false
                    awaitingSince = null
                }
                val changed = live?.phase != answer.phase || live?.answerId != answer.answerId
                live = answer
                if (!changed) return // the text grows unseen: the answer appears whole
                liveTimer?.cancel()
                val wait = when (answer.phase) {
                    LiveAnswer.Phase.THINKING -> null
                    LiveAnswer.Phase.DONE -> LIVE_GRACE
                    LiveAnswer.Phase.FAILED -> LIVE_ERROR
                    LiveAnswer.Phase.RETRYING -> LIVE_RETRY
                }
                if (wait != null) liveTimer = scope.launch {
                    delay(wait)
                    if (answer.phase == LiveAnswer.Phase.DONE && live?.text?.isNotEmpty() == true) liveShown = true else dropLive()
                    redraw()
                }
            }
            else -> return
        }
        redraw()
    }

    private fun dropLive() {
        liveTimer?.cancel()
        live = null
        liveShown = false
    }

    // endregion
    // region Triggers

    /** Once it is known whether the conversation is empty and the triggers have arrived, whichever happens last. */
    private fun considerOpener() {
        val isKnown = destination != null && snapshot.isSynced && !historyFailed && (chatId == null || firstLoad || snapshot.historyExhausted)
        if (openerIsChosen || !isKnown || !core.triggers.isLoaded) return
        openerIsChosen = true
        if (snapshot.outbox.isNotEmpty() || core.uploads.of(destination, chatId).isNotEmpty()) return
        val feed = snapshot.feed
        val isEmpty = feed.messages.isEmpty()
        val choice = core.triggers.choose(
            isEmpty, chatIsActive = !isEmpty && !feed.isClosed,
            teamIsAvailable = if (config.isLoaded) config.availability != ChatConfig.Availability.AWAY else null,
        ) ?: return
        opener = when (val action = choice.nudge.action) {
            is Trigger.Action.Message -> ProactiveOpener(choice.nudge.id, action.text)
            is Trigger.Action.Collect -> ProactiveOpener(choice.nudge.id, fields = action.fields)
            else -> return
        }
        proactive = core.triggers.shown(choice)
        val text = opener?.text
        announce(
            if (text == null) l10n.text("proactive.collectInvitation")
            else l10n.text("aria.new_message_from", config.companyName ?: l10n.text("agent.name.default"), Markdown.plain(text)),
        )
    }

    /** For a message of the visitor. The first one takes it, and keeps it on every retry. */
    fun takeProactive(): ProactiveSend? {
        openerIsChosen = true
        core.triggers.visitorWrote()
        opener?.takeIf { !openerIsEngaged }?.let {
            openerIsEngaged = true
            core.triggers.engaged(it.triggerId)
        }
        return proactive.takeIf { core.consent == true }.also { proactive = null }
    }

    // endregion
    // region Reading

    private var readSent = 0L
    private val dwell = ReadDwell()
    private var dwellTimer: Job? = null
    private var seenKeys = emptySet<String>()

    /** @param keys of rows at least half visible, on an active screen; empty when the screen is left. */
    fun seen(keys: Set<String>) {
        seenKeys = keys
        dwellTimer?.cancel()
        val (chatId, found) = (chatId ?: return) to snapshot
        val rows = view.rows.filter { it.key in keys }
        val from = maxOf(found.readPts, readSent)
        val messages = rows.filterIsInstance<ChatRow.Message>().flatMap { it.album }.filter { !it.isOwn && it.pts > from }.associateBy { it.pts }
        val result = dwell.update(if (found.unread > 0) messages.keys else emptySet(), core.clock.elapsed())
        if (result.next != null) dwellTimer = scope.launch {
            delay(result.next)
            seen(seenKeys)
        }
        if (result.ripe.isNotEmpty()) return markRead(chatId, result.ripe.min()..result.ripe.max())
        // A counter with no message behind it, at the end of the feed: everything is read.
        val nothingUnread = found.unread > 0 && readSent == 0L && found.feed.messages.none { !it.isOwn && it.pts > found.readPts }
        if (rows.isNotEmpty() && atBottom && nothingUnread && isWindowLoaded && found.isSynced) markRead(chatId, null)
    }

    private fun markRead(chatId: Long, range: LongRange?) {
        val before = readSent
        readSent = range?.last ?: Long.MAX_VALUE
        scope.launch {
            val started = epoch
            val again = try {
                core.ask { if (range == null) markRead(chatId) else markRead(chatId, range) }
                range == null // the next message is counted from its own pts
            } catch (error: RSocketException) {
                error !is RSocketException.Remote
            } catch (error: SyncException) {
                error == SyncException.Offline
            }
            if (started != epoch) return@launch
            if (again) readSent = before
            reload()
        }
    }

    // endregion
    // region Writing

    private var typingJob: Job? = null
    private var typingSent = 0L

    /** The text in the field changed, by a hand or by the SDK. */
    fun edited(text: String) {
        if (text.isEmpty()) core.drafts -= slot else core.drafts[slot] = text
        if (text.isBlank()) return stopTyping()
        val chatId = chatId ?: return
        val now = core.clock.elapsed()
        if (typingJob == null || now - typingSent >= TYPING_PERIOD) {
            typingSent = now
            core.signal("chat.typing.start", JSONObject().put("chatId", chatId))
        }
        typingJob?.cancel()
        typingJob = scope.launch {
            delay(TYPING_PERIOD)
            stopTyping()
        }
    }

    fun stopTyping() {
        val job = typingJob ?: return
        typingJob = null
        job.cancel()
        chatId?.let { core.signal("chat.typing.stop", JSONObject().put("chatId", it)) }
    }

    /** Picked files still being copied and cleaned. */
    var preparing by mutableIntStateOf(0)
        private set

    /** Whose files are being chosen: the visitor may change while the gallery is open. */
    private var picksFor: Int? = null

    fun picks() {
        picksFor = epoch
    }

    /**
     * Each file joins as soon as it is ready.
     *
     * @return `false`: they were chosen by a visitor who has left.
     */
    fun <T> attach(picked: List<T>, prepare: suspend (T) -> Picked?): Boolean {
        val started = picksFor ?: epoch
        if (started != epoch) return false
        notice = null
        scope.launch {
            for (source in picked) {
                preparing += 1
                val result = try {
                    prepare(source)
                } finally {
                    preparing -= 1
                }
                // The folder was emptied at the logout, and this one came after.
                if (started != epoch) return@launch withContext(Dispatchers.IO) { result?.file?.delete() }
                val refusal = result?.problem ?: "attachment.error.tooMany".takeIf { result?.file != null && pending.size >= UploadRules.MAX_COUNT }
                if (refusal != null) notice = l10n.text(refusal) else result?.file?.let { pending = pending + it }
            }
        }
        return true
    }

    fun detach(file: Attachment) {
        pending = pending - file
        notice = null
        scope.launch(Dispatchers.IO) { file.delete() }
    }

    fun send() {
        val text = field.text.toString().trim()
        if ((text.isEmpty() && pending.isEmpty()) || text.length > SyncEngine.MAX_TEXT) return
        // Sign-in refused or no network from the start: the text stays in the field, the connection is tried again.
        val destination = destination ?: return core.retry()
        stopTyping()
        val proactive = takeProactive()
        if (pending.isEmpty()) post(text, destination, replyTo?.id, proactive) else core.uploads.start(pending, text, replyTo?.id, destination, proactive, ::sent)
        field.clearText()
        core.drafts -= slot
        pending = emptyList()
        replyTo = null
        notice = null
        toBottom()
    }

    fun post(text: String, to: Destination, replyTo: Long? = null, proactive: ProactiveSend? = null) {
        core.send(text, to, replyTo, proactive = proactive)
        sent()
    }

    private fun sent() {
        if (!scope.isActive) return // the files have outlived the screen
        if (view.soundIsOn) Sound.SENT.play()
        awaitingSince = core.clock.elapsed()
        awaitingTimer?.cancel()
        awaitingTimer = scope.launch {
            delay(AwaitedAnswer.LIMIT)
            redraw()
        }
    }

    fun toBottom() {
        atBottom = true
        newBelow = 0
        target = null
    }

    /** The feed was scrolled. */
    fun scrolled(atBottom: Boolean) {
        this.atBottom = atBottom
        if (atBottom) newBelow = 0
    }

    // endregion
    // region Translation and consent

    /**
     * Offers translation when the team writes in a language other than the interface's. While translation is on, new
     * answers are translated on their own.
     */
    private fun considerTranslation() {
        val state = core.translation
        val chatId = chatId ?: return
        val incoming = snapshot.feed.messages.filter { !it.isOwn && it.text.isNotEmpty() }
        if (state.isOn) return core.translate(chatId, incoming.map { it.id to it.text }, l10n.language)
        if (!state.available || state.asked || offersTranslation) return
        val sample = TranslationState.sample(incoming.map { it.text }) ?: return
        if (sample == foreignSample) return
        foreignSample = sample
        scope.launch {
            val (started, language) = epoch to l10n.language
            val tag = detect(sample)
            val isForeign = if (tag != null) TranslationState.isForeignLanguage(tag, language) else TranslationState.isForeignScript(sample, language)
            if (!isForeign || started != epoch || language != l10n.language) return@launch
            offersTranslation = true
            redraw()
        }
    }

    /** The offer, its cross and the switch in the menu are the same answer. */
    fun answerTranslation(on: Boolean) {
        core.translation.answer(on)
        core.choicesChanged()
    }

    fun toggleOriginal() {
        core.translation.toggleOriginal()
        redraw()
    }

    /** The menu of conversations is open with these; `null`: closed. */
    var recent by mutableStateOf<List<ConversationRow>?>(null)

    fun openRecent() {
        scope.launch { recent = core.read { ConversationRow.all(this) } }
    }

    fun toggleSound() {
        core.sound = !view.soundIsOn
    }

    fun decideConsent(granted: Boolean) {
        asksConsentAgain = false
        core.setConsent(granted, ConsentSource.WIDGET_BANNER)
    }

    // endregion

    // The last one: while the visitor is changing the first drawing happens right here and needs every field above.
    init {
        core.ephemeral += ephemeral
        if (prefill != null) core.drafts[slot] = prefill
        field.setTextAndPlaceCursorAtEnd(core.drafts[slot].orEmpty())
        reload()
    }

    companion object {
        const val TYPING_LIFE = 6_000L
        const val TYPING_PERIOD = 3_000L

        /** How long `NEW_MESSAGE` may take after `Done`. */
        const val LIVE_GRACE = 4_000L
        const val LIVE_ERROR = 6_000L
        const val LIVE_RETRY = 180_000L
    }
}
