package ai.trusend.sdk.chat

import ai.trusend.sdk.auth.AuthRefusal
import ai.trusend.sdk.home.Route
import ai.trusend.sdk.home.preview
import ai.trusend.sdk.rsocket.ConnectionSupervisor.Status
import ai.trusend.sdk.sync.Destination
import ai.trusend.sdk.sync.OutgoingMessage
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@Composable
internal fun ChatScreen(session: ChatSession, host: ChatHost, onLook: (isDark: Boolean) -> Unit) {
    val (config, l10n) = session.config to session.l10n
    Themed(session, onLook) {
        Covered { top, sides, bottom, hasKeyboard ->
            Header(session, host, Modifier.background(LocalLook.current.palette.card).padding(top = top).padding(sides))
            Line()
            Column(Modifier.weight(1f).padding(sides)) {
                // The field takes its height first: the question above it shrinks on a small screen, the field never does.
                Column(Modifier.weight(1f)) {
                    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().semantics { isTraversalGroup = true }) {
                        if (session.view.empty == EmptyFeed.NONE) Feed(session, host) else EmptyView(session)
                        // Drawn over the feed, read before it.
                        Column(Modifier.fillMaxWidth().semantics { isTraversalGroup = true; traversalIndex = -1f }) {
                            if (config.aiEnabled && config.disclosureIsProminent) Disclosure()
                            ConnectionBar(session)
                            PinnedBar(session)
                        }
                        DownButton(session, Modifier.align(Alignment.BottomEnd))
                    }
                    // It waits while the person types: above the keyboard there is room for the conversation only.
                    if (!hasKeyboard && (session.view.asksConsent || session.asksConsentAgain)) ConsentRow(session, host)
                }
                val refusal = (session.view.status as? Status.Refused)?.let {
                    when {
                        it.reason == AuthRefusal.Reason.SIGN_IN_REQUIRED -> l10n.text("sdk.signInRequired")
                        session.view.empty == EmptyFeed.UNAVAILABLE -> null
                        else -> l10n.text("sdk.unavailable")
                    }
                }
                Composer(session, host, session.notice ?: refusal, isRefusal = session.notice == null)
                // Between the field and the keyboard there is no room for a caption.
                if (!config.removeBranding && !hasKeyboard) {
                    Line()
                    Branding()
                }
            }
            Spacer(Modifier.height(bottom))
        }
        SheetView(session, host)
        Announcer(session.announcement) { session.announce("") }
    }
}

// region Header

@Composable
private fun Header(session: ChatSession, host: ChatHost, modifier: Modifier) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val (config, view) = session.config to session.view
    val company = config.companyName
    var menuIsOpen by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = if (host.back == null) 16.dp else 4.dp, top = 8.dp, end = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        host.back?.let { IconButton(Icons.Back, l10n.text("nav.back"), onTap = it) }
        Row(Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Box(Modifier.size(32.dp)) {
                if (view.aiAnswers) BotMark(32.dp) else Avatar(company.orEmpty(), config.logoUrl, 32.dp)
                // Whoever took the conversation, over the organization's logo.
                val face = view.feed.assigneeId?.let(view.feed.senders::get)
                if (!view.aiAnswers && face != null && config.showAgentAvatars) {
                    Avatar(face.name, face.avatarVersion?.let { session.core.avatarUrl(view.feed.assigneeId ?: 0, it) }, 18.dp, Modifier.align(Alignment.BottomEnd).offset(6.dp, 4.dp).border(2.dp, palette.card, CircleShape))
                }
            }
            Column(Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label(if (view.aiAnswers) l10n.text("agent.name.ai") else company ?: l10n.text("chat.title"), Modifier.weight(1f, fill = false), 16.sp, weight = FontWeight.Medium, lines = 1)
                    if (view.aiAnswers) AiBadge()
                }
                if (config.isLoaded) Subtitle(session)
            }
        }
        ConversationsButton(session, host)
        MenuAnchor(menuIsOpen, menu(session, host), atEnd = true, onClose = { menuIsOpen = false }) {
            IconButton(Icons.More, l10n.text("common.settings")) { menuIsOpen = true }
        }
    }
}

/** The latest conversations, a new one and the way to all of them. */
@Composable
private fun ConversationsButton(session: ChatSession, host: ChatHost) {
    val look = LocalLook.current
    val (l10n, formats) = look.l10n to LocalFormats.current
    val recent = session.recent.orEmpty().take(5).map { row ->
        val detail = if (row.isResolved) l10n.text("thread.resolved") else row.date?.let(formats::age).orEmpty()
        MenuItem(preview(row, l10n), isOn = row.chatId == session.chatId, detail = detail, news = if (row.unread > 0) l10n.count("chat.unreadMessages", row.unread) else null) {
            if (row.chatId != session.chatId) host.go(Route.Chat(Destination.Chat(row.chatId)))
        }
    }
    val items = recent + listOf(
        MenuItem(l10n.text("chatList.newConversation"), Icons.Plus, startsGroup = recent.isNotEmpty()) { host.go(Route.Chat(Destination.New(UUID.randomUUID().toString()))) },
        MenuItem(l10n.text("nav.allConversations"), Icons.List) { host.go(Route.Conversations) },
    )
    MenuAnchor(session.recent != null, items, atEnd = true, onClose = { session.recent = null }) {
        val hasNews = session.view.hasUnreadElsewhere
        IconButton(Icons.Chats, l10n.text("home.conversations.title")) { session.openRecent() }
        // On the edge of the icon, in a ring of the header color.
        if (hasNews) Box(Modifier.align(Alignment.TopEnd).padding(8.dp).size(10.dp).background(look.palette.card, CircleShape), Alignment.Center) { Dot(look.palette.destructive) }
    }
}

@Composable
private fun Subtitle(session: ChatSession) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val (config, formats) = session.config to LocalFormats.current
    val replies = formats.replyTime(config.replyTime)?.let { l10n.text("home.replyTime", it) }
    val header = session.view.header
    val (text, dot) = when (header) {
        HeaderStatus.AI -> l10n.text("ai.status.subtitle") to null
        HeaderStatus.TYPING -> l10n.text("agent.typing") to palette.online
        HeaderStatus.RESOLVED -> l10n.text("thread.resolved") to palette.offline
        HeaderStatus.CLOSED -> l10n.text("thread.closed") to palette.offline
        HeaderStatus.ONLINE -> (replies ?: l10n.text("thread.online")) to palette.online
        HeaderStatus.IN_HOURS -> (if (session.view.feed.teamIsAnswering) l10n.text("thread.waiting") else replies ?: l10n.text("thread.waiting")) to palette.warning
        HeaderStatus.AWAY -> (config.nextOpenAt?.takeIf { config.availability == ChatConfig.Availability.AWAY }?.let(formats::backAt) ?: l10n.text("connection.offline")) to palette.offline
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (dot != null) Dot(dot, pulses = header == HeaderStatus.TYPING)
        Label(text, size = 12.sp, color = palette.mutedInk, lines = 1)
    }
}

private fun menu(session: ChatSession, host: ChatHost): List<MenuItem> {
    val (view, l10n) = session.view to session.l10n
    return listOfNotNull(
        MenuItem(l10n.text("navigation.home"), Icons.Home) { host.go(Route.Home) },
        MenuItem(l10n.text("navigation.help"), Icons.Book) { host.go(Route.Help()) }.takeIf { session.config.helpEnabled },
        MenuItem(l10n.text("ai.answer.resolved.needHuman"), Icons.Person, startsGroup = true) { session.actions.askForHuman() }.takeIf { view.aiAnswers && view.feed.answerToEscalateId != null },
        MenuItem(l10n.text("settings.sound"), Icons.Sound, isOn = view.soundIsOn) { session.toggleSound() },
        // The answer to the translation offer is changed here.
        MenuItem(l10n.text("translation.menu"), Icons.Languages, isOn = view.translationIsOn) { session.answerTranslation(!view.translationIsOn) }.takeIf { view.showsTranslationSwitch },
        MenuItem(l10n.text("consent.withdraw"), Icons.Consent) { session.decideConsent(false) }.takeIf { session.config.consentBanner != null && view.consent == true },
        host.close?.let { MenuItem(l10n.text("common.close"), Icons.Close, startsGroup = true, onTap = it) },
    )
}

// endregion
// region Above the feed

@Composable
private fun Disclosure() {
    val look = LocalLook.current
    Row(
        Modifier.fillMaxWidth().background(look.palette.canvas).padding(horizontal = 16.dp, vertical = 6.dp).semantics(mergeDescendants = true) { },
        Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
    ) {
        Icon(Icons.Ai, 14.dp, look.palette.mutedInk)
        Label(look.l10n.text("ai.disclosure.header"), size = 12.sp, color = look.palette.mutedInk)
    }
}

/** Silent while the middle of the screen speaks about the connection, and in the first moments: nobody waits yet. */
@Composable
private fun ConnectionBar(session: ChatSession) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val status = session.view.status
    var wasLost by remember(session) { mutableStateOf(false) }
    var isBack by remember(session) { mutableStateOf(false) }
    LaunchedEffect(status) {
        if (status == Status.Waiting || status == Status.Exhausted) wasLost = true
        if (status != Status.Open || !wasLost) return@LaunchedEffect
        wasLost = false
        isBack = true
        try {
            delay(2_000)
        } finally {
            isBack = false
        }
    }
    val speaks = !session.view.empty.speaksOfConnection
    val text = when {
        speaks && status == Status.Waiting -> l10n.text("connection.reconnecting")
        speaks && status == Status.Exhausted -> l10n.text("connection.error")
        isBack -> l10n.text("connection.back_online")
        else -> null
    }
    Reveal(text != null) {
        // While the bar closes there is no text any more, and it still shows the last one.
        var last by remember { mutableStateOf(text.orEmpty()) }
        if (text != null) last = text
        Row(
            Modifier.fillMaxWidth().background(palette.canvas).heightIn(min = 32.dp).padding(horizontal = 16.dp).semantics { announces(last) },
            Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
        ) {
            if (status == Status.Waiting) Spinner(12.dp, palette.mutedInk) else Dot(if (isBack) palette.online else palette.destructive)
            Label(last, Modifier.clearAndSetSemantics { }, 12.sp, palette.mutedInk)
            if (status == Status.Exhausted) LinkText(l10n.text("error.retry")) { session.core.retry() }
        }
    }
}

@Composable
private fun PinnedBar(session: ChatSession) {
    val message = session.view.feed.message(session.view.feed.pinnedMessageId) ?: return
    val look = LocalLook.current
    val palette = look.palette
    val text = Markdown.plain(session.textOf(message)).ifEmpty { look.l10n.text("reply.attachment") }
    Row(
        Modifier.fillMaxWidth().background(palette.card).drawBehind { drawRect(palette.border, topLeft = Offset(0f, size.height - 1.dp.toPx())) }
            .tap { session.jump(message.id) }.semantics { contentDescription = "${look.l10n.text("pinned.message")}: $text. ${look.l10n.text("reply.scrollToMessage")}" }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
    ) {
        Icon(Icons.Pin, 14.dp, palette.mutedInk)
        Column(Modifier.weight(1f).clearAndSetSemantics { }) {
            Label(look.l10n.text("pinned.message"), size = 12.sp, color = palette.mutedInk, weight = FontWeight.Medium, lines = 1)
            Label(text, lines = 2)
        }
    }
}

// endregion
// region Feed

@Composable
private fun EmptyView(session: ChatSession) {
    val look = LocalLook.current
    val (l10n, config) = look.l10n to session.config
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Alignment.Center) {
        when (session.view.empty) {
            EmptyFeed.LOADING -> Spinner(24.dp, look.palette.mutedInk, Modifier.semantics { announces(l10n.text("aria.loading_messages")) })
            EmptyFeed.OFFLINE -> Notice(Icons.Offline, l10n.text("connection.disconnected"), button = l10n.text("error.retry")) { session.core.retry() }
            EmptyFeed.UNAVAILABLE -> Notice(Icons.Offline, l10n.text("sdk.unavailable"))
            EmptyFeed.WELCOME -> Column(Modifier.padding(24.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
                if (session.view.aiAnswers && config.logoUrl == null) BotMark(56.dp) else Avatar(config.companyName.orEmpty(), config.logoUrl, 56.dp)
                val title = config.welcomeMessage ?: config.companyName?.let { l10n.text("home.welcome.titleCompany", it) } ?: l10n.text("home.welcome.title")
                Label(title, Modifier.semantics { heading() }, 20.sp, weight = FontWeight.SemiBold, align = TextAlign.Center)
                config.homeSubtitle?.let { Label(it, color = look.palette.mutedInk, align = TextAlign.Center) }
            }
            EmptyFeed.NONE -> Unit
        }
    }
}

/** The newest row is number 0 at the bottom: the keyboard and history above never move what is being read. */
@Composable
private fun Feed(session: ChatSession, host: ChatHost) {
    val (view, list) = session.view to session.list
    val rows = remember(view.rows) { view.rows.asReversed() }
    val near = with(LocalDensity.current) { 80.dp.roundToPx() }
    var marked by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(session) {
        snapshotFlow { list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset < near }.distinctUntilChanged().collect(session::scrolled)
    }
    LaunchedEffect(session) {
        snapshotFlow {
            val layout = list.layoutInfo
            if (!session.isActive) return@snapshotFlow emptySet()
            // In a reversed list offsets grow upward from the bottom edge.
            layout.visibleItemsInfo.filter { ReadRule.isSeen(it.offset, it.offset + it.size, 0, layout.viewportEndOffset - layout.afterContentPadding) }.mapTo(HashSet()) { it.key as String }
        }.distinctUntilChanged().collect(session::seen)
    }
    LaunchedEffect(session, view.rows) {
        snapshotFlow { (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= list.layoutInfo.totalItemsCount - 3 }.distinctUntilChanged().collect { if (it) session.loadEarlier() }
    }
    LaunchedEffect(session.target) {
        val target = session.target ?: return@LaunchedEffect
        val index = session.view.rows.asReversed().indexOfFirst { it.key == target.key }
        session.target = null
        if (index < 0) return@LaunchedEffect
        list.scrollToItem(index)
        // The row stands at the bottom edge now; what was asked for is read from its top.
        val layout = list.layoutInfo
        val size = layout.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: 0
        list.scrollToItem(index, minOf(0, size + (layout.viewportEndOffset - layout.viewportStartOffset) / 5 - (layout.viewportEndOffset - layout.viewportStartOffset)))
        if (target.mark) marked = target.key
    }

    val ink = LocalLook.current.palette.ink
    LazyColumn(Modifier.fillMaxSize().semantics { contentDescription = session.l10n.text("aria.message_list") }, list, PaddingValues(top = if (session.config.aiEnabled) 40.dp else 12.dp, bottom = 12.dp), reverseLayout = true) {
        itemsIndexed(rows, key = { _, row -> row.key }, contentType = { _, row -> row::class }) { index, row ->
            val above = rows.getOrNull(index + 1)
            val below = rows.getOrNull(index - 1)
            // Rows that were there when the feed was drawn do not appear one by one.
            val motion = if (LocalStill.current || !session.isSettled) Modifier else Modifier.animateItem(fadeInSpec = tween(Motion.SETTLE), placementSpec = tween(Motion.SETTLE), fadeOutSpec = tween(Motion.QUICK))
            val flash = if (marked == row.key) rememberFlash { marked = null } else null
            // Drawn and not laid out: a view of the row's size may be too tall for the layout.
            Box(motion.fillMaxWidth().drawBehind { if (flash != null) drawRect(ink.copy(alpha = flash.value)) }) {
                RowView(row, above, below, session, host)
            }
        }
    }
}

/** The row the person jumped to lights up for a moment: how strongly, in time. */
@Composable
private fun rememberFlash(onEnd: () -> Unit): Animatable<Float, *> {
    val shade = remember { Animatable(0.08f) }
    LaunchedEffect(Unit) {
        delay(300)
        shade.animateTo(0f, tween(1_200))
        onEnd()
    }
    return shade
}

private fun isOwn(row: ChatRow?): Boolean = row is ChatRow.Outgoing || row is ChatRow.Upload || (row as? ChatRow.Message)?.message?.isOwn == true

@Composable
private fun RowView(row: ChatRow, above: ChatRow?, below: ChatRow?, session: ChatSession, host: ChatHost) {
    val look = LocalLook.current
    val l10n = look.l10n
    val formats = LocalFormats.current
    val (config, view) = session.config to session.view
    @Composable fun message(display: MessageDisplay, starts: Boolean) =
        Box(Modifier.padding(start = 12.dp, end = 12.dp, top = if (starts) 10.dp else 3.dp)) { MessageView(display, session, host) }

    val line = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
    val card = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    when (row) {
        is ChatRow.Message -> {
            val (message, last) = row.message to row.album.last()
            val version = message.avatarVersion
            message(
                MessageDisplay(
                    message = message, isOwn = message.isOwn, isAi = message.isAi, text = session.textOf(message), sender = session.nameOf(message),
                    showsName = row.starts && !message.isOwn && config.showAgentNames, hasAvatarSlot = config.showAgentAvatars,
                    avatarUrl = version?.let { session.core.avatarUrl(message.senderId, it) }, time = if (row.ends) formats.time(last.date) else null,
                    delivery = if (!message.isOwn || !row.ends) null else if (last.pts <= view.read) Delivery.READ else if (last.pts <= view.delivered) Delivery.DELIVERED else Delivery.SENT,
                    reply = message.reply, media = row.album.mapNotNull { it.mediaId }, sources = message.sources, verdict = session.verdictOf(message),
                    isTranslated = row.ends && session.isTranslated(message.id) && !view.showsOriginal,
                    canShowTranslation = row.ends && session.isTranslated(message.id) && view.showsOriginal,
                    joinsAbove = !row.starts, joinsBelow = !row.ends,
                ),
                row.starts,
            )
        }
        is ChatRow.Outgoing -> {
            val failure = (row.draft.state as? OutgoingMessage.State.Failed)?.why
            val quoted = view.feed.message(row.draft.replyTo)
            message(
                MessageDisplay(
                    isOwn = true, text = row.draft.text, delivery = if (failure == null) Delivery.SENDING else Delivery.FAILED, failure = failure?.let(::reasonKey),
                    reply = quoted?.let { ChatMessage.Reply(it.id, it.senderId, session.nameOf(it), session.textOf(it), if (it.mediaId == null) null else "FILE", isDeleted = false) }, media = listOfNotNull(row.draft.mediaId), outgoing = row.draft,
                    joinsAbove = isOwn(above), joinsBelow = below is ChatRow.Outgoing,
                ),
                starts = !isOwn(above),
            )
        }
        is ChatRow.Upload -> session.core.uploads.find(row.id)?.let { batch -> Box(Modifier.padding(start = 12.dp, end = 12.dp, top = if (isOwn(above)) 3.dp else 10.dp)) { UploadView(batch, session, host) } }
        is ChatRow.Stream -> {
            val answer = row.answer
            val joins = (above as? ChatRow.Message)?.message?.isAi == true
            message(
                MessageDisplay(
                    isAi = true, sender = l10n.text("agent.name.ai"), showsName = !joins && config.showAgentNames, hasAvatarSlot = config.showAgentAvatars,
                    text = if (session.liveShown) answer.text else "", sources = if (session.liveShown) answer.sources else emptyList(),
                    notice = when (answer.phase) {
                        LiveAnswer.Phase.FAILED -> l10n.text("ai.answer.error")
                        LiveAnswer.Phase.RETRYING -> l10n.text("ai.answer.retrying")
                        else -> null
                    },
                    isThinking = !session.liveShown && (answer.phase == LiveAnswer.Phase.THINKING || answer.phase == LiveAnswer.Phase.DONE),
                ),
                starts = !joins,
            )
        }
        ChatRow.Typing -> {
            val person = if (view.aiAnswers) null else view.feed.assigneeId?.let { id -> view.feed.senders[id]?.let { id to it } }
            val last = (above as? ChatRow.Message)?.message
            val joins = last != null && !last.isOwn && (if (view.aiAnswers) last.isAi else last.senderId == person?.first)
            message(
                MessageDisplay(
                    isAi = view.aiAnswers, sender = if (view.aiAnswers) l10n.text("agent.name.ai") else person?.second?.name.orEmpty(),
                    showsName = view.aiAnswers && !joins && config.showAgentNames, hasAvatarSlot = config.showAgentAvatars,
                    avatarUrl = person?.let { (id, face) -> face.avatarVersion?.let { session.core.avatarUrl(id, it) } }, isThinking = view.aiAnswers, isTyping = !view.aiAnswers,
                ),
                starts = !joins,
            )
        }
        is ChatRow.Opener -> message(MessageDisplay(text = row.text, sender = config.companyName.orEmpty(), avatarUrl = config.logoUrl, hasAvatarSlot = config.showAgentAvatars), starts = true)
        is ChatRow.Date -> NoteLine(formats.day(row.day), line.semantics { heading() })
        is ChatRow.Note -> NoteLine(noteText(row.note.kind, session, formats), line)
        ChatRow.Unread -> Divider(l10n.text("chat.newMessagesDivider"), line)
        is ChatRow.Loader -> Box(line.fillMaxWidth().heightIn(min = 32.dp), Alignment.Center) {
            if (row.failed) LinkText("${l10n.text("sdk.history.retry")} · ${l10n.text("error.retry")}", color = look.palette.mutedInk) { session.loadEarlier(again = true) } else Spinner(20.dp, look.palette.mutedInk)
        }
        ChatRow.Translation -> TranslationOffer(session, line)
        ChatRow.Prechat -> Box(card) { PrechatCard(session) }
        ChatRow.Collect -> Box(card) { CollectCard(session) }
        ChatRow.Transcript -> Box(card) { TranscriptCard(session, host) }
        is ChatRow.Rating -> Box(card) { RatingCard(row.request, session) }
    }
}

/** Why the message was not sent. A refusal without a reason of its own gets the common advice. */
private fun reasonKey(why: OutgoingMessage.Failure): String = when (why) {
    OutgoingMessage.Failure.Refused("SENSITIVE_DATA_DETECTED") -> "message.failed.sensitive"
    OutgoingMessage.Failure.ConversationLimit -> "chat.error.openDialogsLimit"
    else -> "message.failed.retryHint"
}

private fun noteText(kind: SystemNote.Kind, session: ChatSession, formats: Formats): String {
    val (l10n, config) = session.l10n to session.config
    return when (kind) {
        is SystemNote.Kind.Assigned -> (kind.name ?: session.view.feed.senders[kind.id]?.name)?.takeIf { it.isNotEmpty() }?.let { l10n.text("discussion.assigned.subtitle", it) } ?: l10n.text("discussion.assigned.simple_default")
        SystemNote.Kind.AiResumed -> l10n.text("ai.handoff.backToAi")
        SystemNote.Kind.Resolved -> l10n.text("thread.resolved")
        SystemNote.Kind.Closed -> l10n.text("thread.closed")
        SystemNote.Kind.Handoff -> {
            val reply = formats.replyTime(config.replyTime)
            when (config.availability) {
                ChatConfig.Availability.ONLINE -> reply?.let { l10n.text("handoff.online.replyTime", it) } ?: l10n.text("discussion.assigned.simple_default")
                ChatConfig.Availability.IN_HOURS -> reply?.let { l10n.text("handoff.inHours", it) } ?: l10n.text("handoff.inHours.default")
                ChatConfig.Availability.AWAY -> l10n.text("handoff.away")
            }
        }
    }
}

@Composable
private fun TranslationOffer(session: ChatSession, modifier: Modifier) {
    val look = LocalLook.current
    val (l10n, muted) = look.l10n to look.palette.mutedInk
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        Icon(Icons.Languages, 14.dp, muted)
        LinkText(l10n.text("translation.translateTo", l10n.locale.getDisplayLanguage(l10n.locale)), Modifier.weight(1f, fill = false)) { session.answerTranslation(true) }
        LinkText(l10n.text("translation.offerDecline"), color = muted) { session.answerTranslation(false) }
    }
}

@Composable
private fun DownButton(session: ChatSession, modifier: Modifier) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val scope = rememberCoroutineScope()
    val still = LocalStill.current
    val isShown = !session.atBottom && session.view.empty == EmptyFeed.NONE
    AnimatedVisibility(isShown, modifier, enter = if (still) fadeIn(tween(0)) else fadeIn() + scaleIn(initialScale = 0.8f), exit = if (still) fadeOut(tween(0)) else fadeOut() + scaleOut(targetScale = 0.8f)) {
        val count = session.newBelow
        val label = if (count > 0) "${l10n.text("chat.scrollToLatest")}, ${l10n.count("chat.unreadMessages", count)}" else l10n.text("chat.scrollToLatest")
        Box(
            Modifier.padding(8.dp).size(44.dp).tap {
                scope.launch {
                    if (still) session.list.scrollToItem(0) else session.list.animateScrollToItem(0)
                    session.toBottom()
                }
            }.semantics { contentDescription = label },
            Alignment.Center,
        ) {
            Box(Modifier.size(36.dp).surface(CircleShape, palette.card), Alignment.Center) { Icon(Icons.Down, 18.dp, palette.ink) }
            if (count > 0) Box(Modifier.align(Alignment.TopEnd).heightIn(min = 18.dp).background(look.accent, CircleShape).padding(horizontal = 5.dp).clearAndSetSemantics { }, Alignment.Center) {
                Label(if (count > 99) "99+" else "$count", size = 10.sp, color = look.onAccent, weight = FontWeight.SemiBold, lines = 1)
            }
        }
    }
}

// endregion
