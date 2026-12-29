package ai.trusend.sdk.chat

import ai.trusend.sdk.cut
import ai.trusend.sdk.sync.SyncEngine
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Cuts what was inserted, not what was there: a paste longer than the room left is shortened at a character boundary. */
internal object TextLimit {
    /** @return where the inserted text lies in [new], and what is left of it. `null`: it fits. */
    fun cut(old: CharSequence, new: CharSequence, limit: Int): Triple<Int, Int, String>? {
        if (new.length <= limit) return null
        val before = old.commonPrefixWith(new).length
        val after = minOf(old.commonSuffixWith(new).length, old.length - before, new.length - before)
        val end = new.length - after
        return Triple(before, end, new.substring(before, end).cut(maxOf(0, limit - before - after)))
    }
}

private val limited = InputTransformation {
    TextLimit.cut(originalText, asCharSequence(), SyncEngine.MAX_TEXT)?.let { (start, end, text) -> replace(start, end, text) }
}

/**
 * One line, as in messengers: "plus" on the left, a capsule field, the send arrow inside it. The field grows up to six
 * lines. A refusal stands above it and never blocks it.
 */
@Composable
internal fun Composer(session: ChatSession, host: ChatHost, notice: String?, isRefusal: Boolean) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val focus = remember { FocusRequester() }
    val touches = remember { MutableInteractionSource() }
    val isFocused by touches.collectIsFocusedAsState()
    LaunchedEffect(session) { snapshotFlow { session.field.text.toString() }.collect(session::edited) }
    // "Reply" was chosen: the person is about to write.
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(session.replyTo) {
        if (session.replyTo == null) return@LaunchedEffect
        focus.requestFocus()
        keyboard?.show() // the field may have the focus with the keyboard put away
    }

    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp), Arrangement.spacedBy(6.dp)) {
        if (notice != null) {
            val ink = if (isRefusal) palette.ink else palette.destructive
            Row(Modifier.semantics(mergeDescendants = true) { announces(notice) }, Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Icon(if (isRefusal) Icons.Person else Icons.Alert, 14.dp, ink)
                Label(notice, size = 12.sp, color = ink)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
            if (session.config.attachmentsEnabled) AttachButton(session, host)
            val shape = RoundedCornerShape(20.dp)
            Column(Modifier.weight(1f).surface(shape, palette.card, if (isFocused) palette.ink else palette.input).clip(shape)) {
                Reveal(session.replyTo != null) { ReplyStrip(session) }
                if (session.pending.isNotEmpty() || session.preparing > 0) Chips(session)
                Row(verticalAlignment = Alignment.Bottom) {
                    // With a large font the feed stays visible above the keyboard: no more than a quarter of the screen.
                    val lines = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height / 4 / 22.sp.toPx() }.toInt().coerceIn(2, 6)
                    val hint = l10n.text(if (session.view.aiAnswers || !session.config.aiEnabled) "chat.input.placeholder" else "chat.input.placeholder.team")
                    BasicTextField(
                        session.field, Modifier.weight(1f).heightIn(min = 38.dp).focusRequester(focus).semantics { contentDescription = hint },
                        inputTransformation = limited, textStyle = style(16.sp, palette.ink), keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
                        lineLimits = TextFieldLineLimits.MultiLine(1, lines), interactionSource = touches, cursorBrush = SolidColor(look.accent),
                        decorator = { inner ->
                            Box(Modifier.padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), Alignment.CenterStart) {
                                if (session.field.text.isEmpty()) Label(hint, Modifier.clearAndSetSemantics { }, 16.sp, color = palette.mutedInk, lines = 1)
                                inner()
                            }
                        },
                    )
                    SendButton(l10n.text("aria.send_message"), isReady = session.field.text.isNotBlank() || session.pending.isNotEmpty(), Modifier.padding(4.dp), onTap = session::send)
                }
            }
        }
        val used = session.field.text.length
        if (used >= SyncEngine.MAX_TEXT * 9 / 10) {
            Label("$used / ${SyncEngine.MAX_TEXT}", Modifier.align(Alignment.End), 10.sp, if (used >= SyncEngine.MAX_TEXT) palette.destructive else palette.mutedInk)
        }
    }
}

/** A round arrow. Nothing to send: grey, not a pale brand color, so it does not look half pressed. */
@Composable
internal fun SendButton(label: String, isReady: Boolean, modifier: Modifier = Modifier, size: Dp = 30.dp, isBusy: Boolean = false, onTap: () -> Unit) {
    val look = LocalLook.current
    val fill by animateColorAsState(if (isReady) look.accent else look.palette.muted, label = "send")
    Box(modifier.size(size)) {
        Box(Modifier.overflow(44.dp).tap(enabled = isReady && !isBusy, onTap = onTap).semantics { contentDescription = label }, Alignment.Center) {
            Box(Modifier.size(size).background(fill, CircleShape), Alignment.Center) {
                val ink = if (isReady) look.onAccent else look.palette.mutedInk
                if (isBusy) Spinner(size / 2, ink) else Icon(Icons.Send, size * 0.56f, ink)
            }
        }
    }
}

/** A part that opens and closes smoothly together with the feed above it. */
@Composable
internal fun Reveal(isShown: Boolean, content: @Composable () -> Unit) {
    if (LocalStill.current) {
        if (isShown) content()
        return
    }
    AnimatedVisibility(isShown, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) { content() }
}

@Composable
private fun AttachButton(session: ChatSession, host: ChatHost) {
    val look = LocalLook.current
    val l10n = look.l10n
    var isOpen by remember { mutableStateOf(false) }
    val items = listOfNotNull(
        MenuItem(l10n.text("sdk.attach.camera"), Icons.Camera, onTap = host::camera).takeIf { host.hasCamera },
        MenuItem(l10n.text("sdk.attach.photos"), Icons.Photo, onTap = host::photos),
        MenuItem(l10n.text("sdk.attach.files"), Icons.Folder, onTap = host::files),
    )
    MenuAnchor(isOpen, items, atEnd = false, onClose = { isOpen = false }, Modifier.size(38.dp)) {
        Box(Modifier.overflow(44.dp).tap { isOpen = true }.semantics { contentDescription = l10n.text("aria.attach_file") }, Alignment.Center) {
            Box(Modifier.size(38.dp).background(look.palette.muted, CircleShape), Alignment.Center) { Icon(Icons.Plus, 18.dp, look.palette.ink) }
        }
    }
}

@Composable
private fun ReplyStrip(session: ChatSession) {
    // While the strip closes there is no message any more, and it still shows the last one.
    var last by remember { mutableStateOf(session.replyTo) }
    session.replyTo?.let { last = it }
    val message = last ?: return
    val look = LocalLook.current
    val l10n = look.l10n
    val muted = look.palette.mutedInk
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, top = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Icon(Icons.Reply, 14.dp, muted)
        Column(Modifier.weight(1f)) {
            Label("${l10n.text("reply.replyingTo")} ${session.nameOf(message)}", size = 12.sp, color = muted, weight = FontWeight.Medium, lines = 1)
            Label(Markdown.plain(session.textOf(message)).ifEmpty { l10n.text("reply.attachment") }, size = 12.sp, color = muted, lines = 1)
        }
        IconButton(Icons.Close, l10n.text("reply.cancel"), size = 14.dp, color = muted) { session.replyTo = null }
    }
}

@Composable
private fun Chips(session: ChatSession) {
    val look = LocalLook.current
    val palette = look.palette
    val shape = RoundedCornerShape(Radius.control)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 8.dp, end = 8.dp, top = 8.dp), Arrangement.spacedBy(8.dp)) {
        for (file in session.pending) {
            Box(Modifier.height(64.dp).clip(shape).background(palette.muted).border(1.dp, palette.border, shape)) {
                if (file.isImage) {
                    Picture("file:${file.file}", file.name, Modifier.size(64.dp))
                } else {
                    Row(Modifier.height(64.dp).widthIn(max = 180.dp).padding(start = 10.dp, end = 34.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Icon(Icons.File, 16.dp, palette.mutedInk)
                        Label(file.name, size = 12.sp, weight = FontWeight.Medium, lines = 2)
                    }
                }
                Box(
                    Modifier.align(Alignment.TopEnd).size(36.dp).tap { session.detach(file) }.semantics { contentDescription = look.l10n.text("aria.remove_attachment", file.name) },
                    Alignment.TopEnd,
                ) { Box(Modifier.padding(4.dp).size(20.dp).background(palette.card, CircleShape), Alignment.Center) { Icon(Icons.Close, 12.dp, palette.ink) } }
            }
        }
        if (session.preparing > 0) Box(Modifier.size(64.dp).clip(shape).background(palette.muted), Alignment.Center) { Spinner(20.dp, palette.mutedInk) }
    }
}
