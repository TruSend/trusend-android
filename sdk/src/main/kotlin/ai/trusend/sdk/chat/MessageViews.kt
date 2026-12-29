package ai.trusend.sdk.chat

import ai.trusend.sdk.sync.OutgoingMessage
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** What the chat can ask of the fragment around it. */
internal interface ChatHost : ScreenHost {
    val hasCamera: Boolean

    fun camera()
    fun photos()
    fun files()

    /** Opens a file of the conversation in another app. */
    fun view(file: File)
    fun share(file: File)
}

internal enum class Delivery { SENDING, SENT, DELIVERED, READ, FAILED }

/** Everything needed to draw one message: from the log, still in flight, or a live AI answer. */
internal data class MessageDisplay(
    val message: ChatMessage? = null,
    val isOwn: Boolean = false,
    val isAi: Boolean = false,
    val text: String = "",
    /** Whose face stands next to the bubble. */
    val sender: String = "",
    /** The name is above the first message of a group. */
    val showsName: Boolean = false,
    /** Every incoming row of a group has room for the avatar: the text does not jump when it appears. */
    val hasAvatarSlot: Boolean = false,
    val avatarUrl: String? = null,
    val time: String? = null,
    val delivery: Delivery? = null,
    /** String key of the reason. */
    val failure: String? = null,
    val reply: ChatMessage.Reply? = null,
    val media: List<Long> = emptyList(),
    val sources: List<Source> = emptyList(),
    val verdict: AnswerVerdicts.Mark? = null,
    val isTranslated: Boolean = false,
    val canShowTranslation: Boolean = false,
    val isThinking: Boolean = false,
    /** Typing of a person: a bubble with dots. */
    val isTyping: Boolean = false,
    /** A line instead of the answer. */
    val notice: String? = null,
    /** Neighbors of the group: the corners on their side are smaller. */
    val joinsAbove: Boolean = false,
    val joinsBelow: Boolean = false,
    val outgoing: OutgoingMessage? = null,
) {
    /** AI answers with text without a bubble. */
    val isGhost: Boolean get() = isAi && !isOwn
}

private val quickReactions = listOf("👍", "❤️", "😊", "🔥", "👏")

@Composable
internal fun MessageView(display: MessageDisplay, session: ChatSession, host: ChatHost) {
    val message = display.message
    val slot = if (display.hasAvatarSlot && !display.isOwn) 40.dp else 0.dp
    // Name and time line are aligned with the text of the bubble; an answer without a bubble has no inset.
    val inset = if (display.isGhost) 0.dp else 14.dp
    val cards = message?.cards.orEmpty()
    val isWide = display.isGhost || cards.isNotEmpty()
    val side = if (display.isOwn) Alignment.End else Alignment.Start
    SwipeToReply(message?.takeIf { !display.isOwn }, session) {
        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(5.dp), side) {
            if (display.showsName) Header(display, Modifier.padding(start = slot + inset))
            Row(if (isWide) Modifier.fillMaxWidth() else Modifier.share(0.8f, slot), Arrangement.spacedBy(8.dp), Alignment.Bottom) {
                // Rises into the empty space beside the name: an answer of one line is lower than the avatar.
                if (slot > 0.dp) Box(Modifier.pullUp(10.dp).size(32.dp)) {
                    if (!display.joinsBelow) if (display.isAi) BotMark(32.dp) else Avatar(display.sender, display.avatarUrl, 32.dp)
                }
                Column(if (isWide) Modifier.weight(1f) else Modifier, Arrangement.spacedBy(10.dp), side) {
                    BubbleWithMenu(display, session, host)
                    if (message != null) for (card in cards) CardView(card, message, session, host)
                    if (message != null && message.reactions.isNotEmpty()) Reactions(message, session, Modifier.pullUp(16.dp).padding(horizontal = inset))
                }
            }
            Meta(display, session, Modifier.padding(start = slot + if (display.isOwn) 0.dp else inset, end = if (display.isOwn) inset else 0.dp))
        }
    }
}

/** Up to [part] of the row, [extra] past that. */
private fun Modifier.share(part: Float, extra: Dp): Modifier = this.layout { measurable, constraints ->
    val width = minOf(constraints.maxWidth, (constraints.maxWidth * part).roundToInt() + extra.roundToPx())
    val view = measurable.measure(constraints.copy(minWidth = 0, maxWidth = width))
    layout(view.width, view.height) { view.placeRelative(0, 0) }
}

private fun Modifier.pullUp(by: Dp): Modifier = this.layout { measurable, constraints ->
    val view = measurable.measure(constraints)
    layout(view.width, maxOf(0, view.height - by.roundToPx())) { view.placeRelative(0, -by.roundToPx()) }
}

/** Hidden from TalkBack: every message names its author. */
@Composable
private fun Header(display: MessageDisplay, modifier: Modifier) {
    Row(modifier.clearAndSetSemantics { }, Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Label(display.sender, Modifier.weight(1f, fill = false), 12.sp, LocalLook.current.palette.mutedInk, FontWeight.Medium, lines = 1)
        if (display.isAi) AiBadge()
    }
}

/** The word is not translated, as in the widget; TalkBack reads the translation with the message. */
@Composable
internal fun AiBadge(modifier: Modifier = Modifier) {
    val palette = LocalLook.current.palette
    Box(modifier.background(palette.muted, RoundedCornerShape(Radius.mark)).padding(horizontal = 6.dp, vertical = 2.dp).clearAndSetSemantics { }) {
        Label("AI", size = 10.sp, color = palette.mutedInk, weight = FontWeight.SemiBold, lines = 1)
    }
}

// region Bubble

@Composable
private fun BubbleWithMenu(display: MessageDisplay, session: ChatSession, host: ChatHost) {
    val hasContent = display.reply != null || display.media.isNotEmpty() || display.isThinking || display.isTyping || display.text.isNotEmpty() ||
        display.notice != null || display.sources.any { it.url != null || it.slug != null }
    if (!hasContent) return
    val l10n = LocalLook.current.l10n
    val view = LocalView.current
    val message = display.message
    var isOpen by remember { mutableStateOf(false) }
    val copy = {
        copy(view.context, Markdown.plain(display.text))
        session.announce(l10n.text("message.copied"))
    }
    val state = when (display.delivery) {
        Delivery.SENDING -> "message.status.sending"
        Delivery.SENT -> "message.status.sent"
        Delivery.DELIVERED -> "message.status.delivered"
        Delivery.READ -> "message.status.read"
        Delivery.FAILED -> "message.notSent"
        null -> null
    }?.let { l10n.text(it) }
    val plain = remember(display.text) { Markdown.plain(display.text) }
    // TalkBack reads a message as a whole: who, what, when and in which state. The text comes from here and not from the
    // bubble: of a long answer TalkBack would read only the part that is on the screen.
    val spoken = listOfNotNull(
        if (display.isOwn) l10n.text("aria.your_message") else display.sender.ifEmpty { l10n.text("aria.message_from_support") },
        l10n.text("ai.answer.label").takeIf { display.isAi },
        if (display.isTyping) l10n.text("agent.typing") else plain,
        l10n.text("reply.attachment").takeIf { display.media.isNotEmpty() }, display.time, state,
    ).filter { it.isNotEmpty() }.joinToString(", ")
    val links = remember(display.text) { Markdown.links(display.text) }
    val hasMenu = message != null && (!display.isOwn || display.text.isNotEmpty())
    val open = {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        isOpen = true
    }
    Box(
        Modifier.then(if (hasMenu) Modifier.longPress(message.id, open) else Modifier).semantics(mergeDescendants = true) {
            contentDescription = spoken
            val opens = links.map { (name, url) -> CustomAccessibilityAction("${l10n.text("chat.products.open")}: $name") { host.open(url); true } }
            customActions = opens
            if (!hasMenu) return@semantics
            onLongClick { open(); true }
            // The same as in the menu and in the swipe: gestures are not available to TalkBack.
            customActions = buildList {
                addAll(opens)
                if (!display.isOwn) {
                    add(CustomAccessibilityAction(l10n.text("reply.action")) { session.replyTo = message; true })
                    quickReactions.mapTo(this) { emoji -> CustomAccessibilityAction(l10n.text("reactions.reactWith", emoji)) { session.actions.toggleReaction(emoji, message); true } }
                }
                if (display.text.isNotEmpty()) add(CustomAccessibilityAction(l10n.text("message.copy")) { copy(); true })
            }
        },
    ) {
        BubbleView(display, session, host)
        if (isOpen && message != null) {
            val items = listOfNotNull(
                MenuItem(l10n.text("sdk.reply"), Icons.Reply) { session.replyTo = message }.takeIf { !display.isOwn },
                MenuItem(l10n.text("message.copy"), Icons.Copy, onTap = copy).takeIf { display.text.isNotEmpty() },
                MenuItem(l10n.text("sdk.selectText"), Icons.Select) { session.sheet = Sheet.Text(display.text) }.takeIf { display.text.isNotEmpty() },
            )
            Menu(items, atEnd = display.isOwn, onClose = { isOpen = false }, top = if (display.isOwn) null else ({ QuickReactions(message, session) { isOpen = false } }))
        }
    }
}

private fun copy(context: Context, text: String) = context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))

/** A hold anywhere on the bubble, over links and pictures too: they do not get the tap that follows. */
private fun Modifier.longPress(key: Any, onHold: () -> Unit): Modifier = this.pointerInput(key) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        try {
            withTimeout(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation(PointerEventPass.Initial) }
        } catch (_: PointerEventTimeoutCancellationException) {
            onHold()
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
}

@Composable
private fun QuickReactions(message: ChatMessage, session: ChatSession, close: () -> Unit) {
    val look = LocalLook.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), Arrangement.SpaceBetween) {
        for (emoji in quickReactions) {
            val isMine = session.ownId in message.reactions[emoji].orEmpty()
            Box(
                Modifier.size(44.dp).tap {
                    close()
                    session.actions.toggleReaction(emoji, message)
                }.semantics { contentDescription = look.l10n.text("reactions.reactWith", emoji) },
                Alignment.Center,
            ) {
                Box(Modifier.size(38.dp).background(if (isMine) look.palette.muted else Color.Transparent, CircleShape), Alignment.Center) { Label(emoji, Modifier.clearAndSetSemantics { }, 20.sp) }
            }
        }
    }
}

@Composable
private fun BubbleView(display: MessageDisplay, session: ChatSession, host: ChatHost) {
    val look = LocalLook.current
    val palette = look.palette
    val ink = if (display.isOwn) look.onOwnBubble else palette.ink
    val content = @Composable {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (display.reply != null) Quote(display.reply, ink, session)
            if (display.media.isNotEmpty()) MediaGrid(display.media, session, host)
            if (display.isTyping) {
                TypingDots()
            } else if (display.isThinking) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TypingDots()
                    Label(look.l10n.text("typing.thinking"), color = palette.mutedInk)
                }
            } else if (display.text.isNotEmpty()) {
                // Only the visitor's own long message is folded: they know what they wrote. An answer is needed whole.
                if (display.isOwn) FoldedText(display.text, ink, display.message?.id, session, host) else RichText(display.text, ink, host, Modifier.clearAndSetSemantics { })
            }
            if (display.notice != null) Label(display.notice, color = palette.mutedInk)
            if (display.sources.any { it.url != null || it.slug != null }) Sources(display.sources, session, host)
        }
    }
    if (display.isGhost) return content()
    val (above, below) = listOf(display.joinsAbove, display.joinsBelow).map { if (it) Radius.joint else Radius.bubble }
    val shape = if (display.isOwn) RoundedCornerShape(topStart = Radius.bubble, topEnd = above, bottomEnd = below, bottomStart = Radius.bubble)
    else RoundedCornerShape(topStart = above, topEnd = Radius.bubble, bottomEnd = Radius.bubble, bottomStart = below)
    // A picture without a caption fills the whole bubble.
    val isPicture = display.media.isNotEmpty() && display.reply == null && display.text.isEmpty() && display.sources.isEmpty()
    Box(
        Modifier.alpha(if (display.delivery == Delivery.SENDING) 0.6f else 1f).clip(shape).background(if (display.isOwn) look.ownBubble else palette.muted)
            .then(if (display.delivery == Delivery.FAILED) Modifier.border(1.dp, palette.destructive.copy(alpha = 0.5f), shape) else Modifier)
            .then(if (isPicture) Modifier else Modifier.padding(horizontal = 14.dp, vertical = 9.dp)),
    ) { content() }
}

/** Text with message markup. Links go through the app's handler. */
@Composable
internal fun RichText(text: String, ink: Color, host: ScreenHost, modifier: Modifier = Modifier) {
    val blocks = remember(text, ink, host) { Markdown.blocks(text, ink, host::open) }
    Column(modifier) {
        for (block in blocks) {
            if (block.marker == null) {
                Label(block.text, size = 16.sp, color = ink)
            } else {
                // A line of its own text loses the room above and below; the padding gives it back.
                Row(Modifier.padding(vertical = 2.dp)) {
                    val width = with(LocalDensity.current) { 16.sp.toDp() * 1.4f }
                    Label(block.marker, Modifier.width(width), 16.sp, ink, lines = 1)
                    Label(block.text, Modifier.weight(1f, fill = false), 16.sp, ink)
                }
            }
        }
    }
}

@Composable
private fun FoldedText(text: String, ink: Color, id: Long?, session: ChatSession, host: ChatHost) {
    val l10n = LocalLook.current.l10n
    val density = LocalDensity.current
    var height by remember(text) { mutableIntStateOf(0) }
    val folds = id != null && with(density) { FoldRule.folds(height.toDp().value, fontScale) }
    val isExpanded = id == null || id in session.expanded
    RichText(
        text, ink, host,
        Modifier.clearAndSetSemantics { }.clipToBounds().layout { measurable, constraints ->
            val view = measurable.measure(constraints)
            height = view.height
            val shown = if (folds && !isExpanded) FoldRule.height((16.sp * 1.375f).toDp().value, fontScale).dp.roundToPx() else view.height
            layout(view.width, minOf(shown, view.height)) { view.placeRelative(0, 0) }
        },
    )
    if (folds) LinkText(l10n.text(if (isExpanded) "message.showLess" else "message.showMore"), color = ink) { session.toggleExpanded(id!!) }
}

@Composable
private fun Quote(reply: ChatMessage.Reply, ink: Color, session: ChatSession) {
    val l10n = LocalLook.current.l10n
    val author = session.nameOf(reply)
    val text = session.core.translation.shown(reply.messageId) ?: reply.text
    val snippet = when {
        reply.isDeleted -> l10n.text("sdk.deleted")
        text != null -> Markdown.plain(text)
        else -> l10n.text(if (reply.mediaType == null) "reply.message" else "reply.attachment")
    }
    Row(
        Modifier.height(IntrinsicSize.Min).tap { session.jump(reply.messageId) }.semantics { contentDescription = "${l10n.text("reply.scrollToMessage")}: $author, $snippet" },
        Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(ink.copy(alpha = 0.5f), CircleShape))
        Column(Modifier.clearAndSetSemantics { }) {
            Label(author, size = 12.sp, color = ink, weight = FontWeight.Medium, lines = 1)
            Label(snippet, size = 12.sp, color = ink.copy(alpha = 0.7f), lines = 2)
        }
    }
}

@Composable
private fun Sources(sources: List<Source>, session: ChatSession, host: ChatHost) {
    val look = LocalLook.current
    val shape = RoundedCornerShape(Radius.control)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Label(look.l10n.text("ai.answer.sources"), size = 12.sp, color = look.palette.mutedInk, weight = FontWeight.Medium)
        for (source in sources) {
            // A title that leads nowhere is useless.
            val open: () -> Unit = when {
                source.url != null -> ({ host.open(source.url) })
                source.slug != null -> ({ session.sheet = Sheet.Source(source.slug, source.title) })
                else -> continue
            }
            Row(
                Modifier.tap(onTap = open).heightIn(min = 40.dp).background(look.palette.card, shape).border(1.dp, look.palette.border, shape).padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
            ) {
                Icon(if (source.isProduct) Icons.Product else Icons.File, 14.dp, look.palette.ink)
                Label(source.title, weight = FontWeight.Medium, lines = 1)
            }
        }
    }
}

// endregion
// region Files

@Composable
private fun MediaGrid(ids: List<Long>, session: ChatSession, host: ChatHost) {
    if (ids.size == 1) return MediaTile(ids, 0, 240.dp, 180.dp, session, host)
    // The fourth tile says how many more there are; an odd last one takes the whole width.
    val shown = minOf(ids.size, 4)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for (row in (0 until shown).chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            for (index in row) MediaTile(ids, index, if (row.size == 1) 243.dp else 120.dp, 120.dp, session, host, more = if (index == 3) ids.size - 4 else 0)
        }
    }
}

@Composable
private fun MediaTile(ids: List<Long>, index: Int, width: Dp, height: Dp, session: ChatSession, host: ChatHost, more: Int = 0) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val id = ids[index]
    val media = session.media
    LaunchedEffect(id, media.isUnavailable(id), session.view.status) { media.load(id) }
    val info = media.info(id)
    val isOpening = media.opening == id
    val open = { if (media.isUnavailable(id)) media.load(id, again = true) else session.actions.openMedia(ids, index, host) }
    if (info != null && ids.size == 1 && !info.isImage && !info.isVideo) {
        val size = LocalFormats.current.size(info.size)
        Row(
            Modifier.width(240.dp).background(palette.muted).tap(onTap = open).semantics { contentDescription = "${info.name}, $size" }.padding(12.dp),
            Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
        ) {
            if (isOpening) Spinner(24.dp, palette.mutedInk) else Icon(Icons.File, 24.dp, palette.mutedInk)
            Column(Modifier.weight(1f).clearAndSetSemantics { }) {
                Label(info.name, weight = FontWeight.Medium, lines = 2)
                Label(size, size = 12.sp, color = palette.mutedInk)
            }
        }
        return
    }
    val label = when {
        more > 0 -> l10n.text("album.tile.more", more)
        info == null -> if (media.isUnavailable(id)) "${l10n.text("media.unavailable")}. ${l10n.text("media.retry")}" else l10n.text("media.loading")
        !info.isImage -> info.name
        ids.size > 1 -> l10n.text("album.tile.open", "${index + 1}", "${ids.size}")
        else -> l10n.text("media.open")
    }
    Box(Modifier.size(width, height).background(palette.muted).tap(onTap = open).semantics { contentDescription = label }, Alignment.Center) {
        if (info == null) {
            if (media.isUnavailable(id)) Label(l10n.text("media.unavailable"), Modifier.padding(8.dp).clearAndSetSemantics { }, 12.sp, palette.mutedInk, align = TextAlign.Center)
            else Spinner(20.dp, palette.mutedInk)
        } else if (info.isImage) {
            val image by produceState<ImageBitmap?>(Images.cached(info.url)?.asImageBitmap(), info) { value = media.picture(info)?.asImageBitmap() }
            image?.let { Image(it, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop) }
        } else {
            Icon(if (info.isVideo) Icons.Play else Icons.File, 36.dp, palette.mutedInk)
        }
        if (more > 0) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.5f)).clearAndSetSemantics { }, Alignment.Center) { Label("+$more", size = 20.sp, color = Color.White, weight = FontWeight.SemiBold) }
        if (isOpening) Box(Modifier.size(40.dp).background(Color.Black.copy(alpha = 0.5f), CircleShape), Alignment.Center) { Spinner(20.dp, Color.White) }
    }
}

/** The visitor's files on their way: tiles with progress and the caption. */
@Composable
internal fun UploadView(batch: UploadBatch, session: ChatSession, host: ChatHost) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(5.dp), Alignment.End) {
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (row in batch.items.withIndex().take(4).chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((index, item) in row) UploadTile(item, if (index == 3) batch.items.size - 4 else 0)
            }
        }
        if (batch.caption.isNotEmpty()) MessageView(MessageDisplay(isOwn = true, text = batch.caption, delivery = if (batch.hasFailure) Delivery.FAILED else Delivery.SENDING, failure = null), session, host)
        if (batch.hasFailure) {
            FailureMark(l10n.text("message.failed.retryHint"), { session.core.uploads.retry(batch) }, { session.core.uploads.discard(batch) }, Modifier.padding(end = 14.dp))
        } else {
            Label(l10n.text("album.uploadedOf", "${batch.uploaded}", "${batch.items.size}"), Modifier.padding(end = 14.dp), 12.sp, palette.mutedInk)
        }
    }
}

@Composable
private fun UploadTile(item: UploadItem, more: Int) {
    val palette = LocalLook.current.palette
    Box(Modifier.size(72.dp).clip(RoundedCornerShape(Radius.control)).background(palette.muted), Alignment.Center) {
        if (item.attachment.isImage) Picture("file:${item.attachment.file}", null, Modifier.matchParentSize()) else Icon(Icons.File, 24.dp, palette.mutedInk)
        if (item.mediaId == null) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.35f)), Alignment.Center) {
            if (item.failed) Icon(Icons.Alert, 20.dp, Color.White) else Canvas(Modifier.size(28.dp)) {
                val line = Stroke(3.dp.toPx(), cap = StrokeCap.Round)
                drawArc(Color.White.copy(alpha = 0.35f), 0f, 360f, false, style = line)
                drawArc(Color.White, -90f, 360f * maxOf(0.03f, item.progress), false, style = line)
            }
        }
        if (more > 0) Label("+$more", size = 20.sp, color = Color.White, weight = FontWeight.SemiBold)
    }
}

// endregion
// region Under the bubble

@Composable
private fun Reactions(message: ChatMessage, session: ChatSession, modifier: Modifier) {
    val look = LocalLook.current
    val palette = look.palette
    Row(modifier, Arrangement.spacedBy(2.dp)) {
        for ((emoji, people) in message.reactions) {
            val isMine = session.ownId in people
            val label = look.l10n.text("reactions.reactWith", emoji) + if (people.size > 1) ", ${people.size}" else ""
            // The pill is cut out of the bubble by a ring of the background color; the visitor's own is outlined.
            // Others' reactions to the visitor's own message are only shown.
            Box(Modifier.background(palette.canvas, CircleShape).padding(3.dp).tap(enabled = !message.isOwn) { session.actions.toggleReaction(emoji, message) }.semantics { contentDescription = label }) {
                Box(
                    Modifier.background(palette.muted, CircleShape).then(if (isMine) Modifier.border(1.5.dp, palette.ink, CircleShape) else Modifier)
                        .padding(horizontal = 6.dp, vertical = 2.dp).clearAndSetSemantics { },
                ) { Label(if (people.size > 1) "$emoji ${people.size}" else emoji, weight = FontWeight.Medium, lines = 1) }
            }
        }
    }
}

/** Time, "edited", delivery and the rating of an AI answer. */
@Composable
private fun Meta(display: MessageDisplay, session: ChatSession, modifier: Modifier) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val muted = palette.mutedInk
    val message = display.message
    val hasMeta = display.time != null || message?.isEdited == true || display.isTranslated || display.canShowTranslation || display.delivery != null || display.verdict != null
    if (!hasMeta) return
    Row(modifier.heightIn(min = 16.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        if (display.time != null) Label(display.time, Modifier.clearAndSetSemantics { }, 12.sp, muted, lines = 1)
        if (message?.isEdited == true) {
            BasicText(l10n.text("message.edited"), style = TextStyle(muted.copy(alpha = 0.7f), 10.sp, fontStyle = FontStyle.Italic))
        }
        if (display.isTranslated) Label(l10n.text("translation.translated"), size = 12.sp, color = muted, lines = 1)
        if (display.isTranslated || display.canShowTranslation) {
            LinkText(l10n.text(if (display.isTranslated) "translation.showOriginal" else "translation.showTranslation"), Modifier.fingerOnly()) { session.toggleOriginal() }
        }
        when (display.delivery) {
            Delivery.SENDING -> Icon(Icons.Clock, 12.dp, muted.copy(alpha = 0.7f))
            Delivery.SENT -> Icon(Icons.Check, 14.dp, muted.copy(alpha = 0.7f))
            Delivery.DELIVERED -> Icon(Icons.Checks, 14.dp, muted.copy(alpha = 0.6f))
            Delivery.READ -> Icon(Icons.Checks, 14.dp, palette.ink)
            Delivery.FAILED -> display.outgoing?.let { draft ->
                FailureMark(l10n.text(display.failure ?: "message.failed.retryHint"), { session.core.retry(draft.id) }, { session.core.discard(draft.id) })
            }
            null -> Unit
        }
        if (display.verdict != null && message != null) {
            for ((isUp, icon) in listOf(true to Icons.Up, false to Icons.ThumbDown)) {
                val isChosen = display.verdict == if (isUp) AnswerVerdicts.Mark.UP else AnswerVerdicts.Mark.DOWN
                val label = l10n.text(if (isUp) "ai.answer.resolved.yes" else "ai.answer.resolved.no")
                Box(
                    Modifier.size(24.dp, 16.dp).overflow(44.dp).tap(enabled = display.verdict == AnswerVerdicts.Mark.ASK) { session.actions.rateAnswer(message, isUp) }
                        .semantics {
                            contentDescription = "${l10n.text("ai.answer.resolved.prompt")} $label"
                            if (isChosen) selected = true
                        },
                    Alignment.Center,
                ) { Icon(icon, 14.dp, if (isChosen) palette.ink else muted) }
            }
            if (session.config.showHumanButton && session.view.aiAnswers && display.verdict == AnswerVerdicts.Mark.ASK) {
                LinkText(l10n.text("ai.answer.resolved.needHuman"), Modifier.fingerOnly()) { session.actions.askForHuman() }
            }
        }
    }
}

/** The view takes a line of text in the layout, while the finger gets its whole height. */
private fun Modifier.fingerOnly(): Modifier = this.layout { measurable, constraints ->
    val view = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    val height = minOf(view.height, 16.dp.roundToPx())
    layout(view.width, height) { view.placeRelative(0, (height - view.height) / 2) }
}

/** An error is an icon, not a text under the bubble: a tap shows the reason, retry and delete. */
@Composable
private fun FailureMark(reason: String, retry: () -> Unit, discard: () -> Unit, modifier: Modifier = Modifier) {
    val look = LocalLook.current
    val l10n = look.l10n
    var isOpen by remember { mutableStateOf(false) }
    Box(modifier.size(16.dp)) {
        Box(
            Modifier.overflow(44.dp).tap { isOpen = true }.semantics { contentDescription = "${l10n.text("message.notSent")}. ${l10n.text("message.tapToRetry")}" },
            Alignment.Center,
        ) { Icon(Icons.Alert, 14.dp, look.palette.destructive) }
        if (isOpen) {
            Menu(
                listOf(MenuItem(l10n.text("message.retrySending"), Icons.Retry, onTap = retry), MenuItem(l10n.text("message.deleteMessage"), Icons.Trash, isDangerous = true, onTap = discard)),
                atEnd = true, onClose = { isOpen = false },
            ) { Label(reason, Modifier.padding(horizontal = 14.dp, vertical = 10.dp), 12.sp, look.palette.mutedInk) }
        }
    }
}

// endregion

/** An incoming message is pulled toward the end of the line to answer it. */
@Composable
private fun SwipeToReply(message: ChatMessage?, session: ChatSession, content: @Composable () -> Unit) {
    if (message == null) return content()
    val palette = LocalLook.current.palette
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val pulled = remember { Animatable(0f) }
    Box(
        Modifier.pointerInput(message.id, direction) {
            var distance = 0f
            var isIgnored = false
            fun release() {
                if (!isIgnored && SwipeReplyRule.isArmed(distance)) session.replyTo = message
                scope.launch { pulled.animateTo(0f) }
            }
            detectHorizontalDragGestures(
                onDragStart = {
                    distance = 0f
                    // The edge of the screen belongs to the system "back".
                    val fromEdge = if (direction > 0) it.x else size.width - it.x
                    isIgnored = fromEdge < 32.dp.toPx()
                },
                onDragEnd = ::release, onDragCancel = { scope.launch { pulled.animateTo(0f) } },
            ) { change, by ->
                if (isIgnored) return@detectHorizontalDragGestures
                change.consume()
                val wasArmed = SwipeReplyRule.isArmed(distance)
                distance += by.toDp().value * direction
                if (SwipeReplyRule.isArmed(distance) && !wasArmed) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                scope.launch { pulled.snapTo(SwipeReplyRule.offset(distance)) }
            }
        },
    ) {
        if (pulled.value > 1) {
            val part = (pulled.value / SwipeReplyRule.THRESHOLD).coerceIn(0f, 1f)
            Box(Modifier.align(Alignment.CenterStart).offset(x = 8.dp).size(32.dp).graphicsLayer { alpha = part; scaleX = 0.6f + 0.4f * part; scaleY = scaleX }.background(palette.muted, CircleShape), Alignment.Center) {
                Icon(Icons.Reply, 16.dp, palette.ink)
            }
        }
        Box(Modifier.offset { IntOffset(pulled.value.dp.roundToPx(), 0) }) { content() }
    }
}

/** One line of the feed between messages. */
@Composable
internal fun NoteLine(text: String, modifier: Modifier = Modifier) =
    Label(text, modifier.fillMaxWidth().padding(horizontal = 24.dp), 12.sp, LocalLook.current.palette.mutedInk, align = TextAlign.Center)

/** Line, label, line. */
@Composable
internal fun Divider(text: String, modifier: Modifier = Modifier) {
    val palette = LocalLook.current.palette
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Spacer(Modifier.weight(1f).height(1.dp).background(palette.border))
        Label(text, size = 12.sp, color = palette.mutedInk, weight = FontWeight.Medium)
        Spacer(Modifier.weight(1f).height(1.dp).background(palette.border))
    }
}
