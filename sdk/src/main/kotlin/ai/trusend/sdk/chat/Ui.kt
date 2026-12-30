package ai.trusend.sdk.chat

import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** On-screen motion durations, ms. */
internal object Motion {
    /** In-place state change: ticks, the send button, the header line. */
    const val QUICK = 180

    /** Appearance and removal: a new row, the reply strip, the "down" button. */
    const val SETTLE = 320
}

/** The person asked the system to remove animations. */
internal val LocalStill = staticCompositionLocalOf { false }

@Composable
internal fun isStill(): Boolean {
    val context = LocalContext.current
    return remember(context) { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/** Text sizes follow the widget scale: 20, 16, 14, 12, 10. They grow with the person's font setting. */
@Composable
internal fun Label(
    text: String, modifier: Modifier = Modifier, size: TextUnit = 14.sp, color: Color = LocalLook.current.palette.ink, weight: FontWeight = FontWeight.Normal,
    align: TextAlign = TextAlign.Start, lines: Int = Int.MAX_VALUE,
) = Label(AnnotatedString(text), modifier, size, color, weight, align, lines)

@Composable
internal fun Label(
    text: AnnotatedString, modifier: Modifier = Modifier, size: TextUnit = 14.sp, color: Color = LocalLook.current.palette.ink, weight: FontWeight = FontWeight.Normal,
    align: TextAlign = TextAlign.Start, lines: Int = Int.MAX_VALUE,
) = BasicText(text, modifier, style(size, color, weight, align), maxLines = lines, overflow = TextOverflow.Ellipsis)

/** The name of a link. The real address stands under it and is never cut: a long name would push it out of sight. */
@Composable
internal fun LinkName(
    name: LinkLabel.Name, modifier: Modifier = Modifier, color: Color = LocalLook.current.palette.ink, align: TextAlign = TextAlign.Start, lines: Int = Int.MAX_VALUE,
) = Column(modifier, horizontalAlignment = if (align == TextAlign.Center) Alignment.CenterHorizontally else Alignment.Start) {
    Label(name.text, color = color, weight = FontWeight.Medium, align = align, lines = lines)
    if (name.address != null) Label(name.address, color = color, weight = FontWeight.Medium, align = align)
}

/**
 * Reads in the direction of its own letters (an English title in an Arabic chat keeps its question mark at the end), but
 * stands at the side where lines of the chat begin. [TextAlign.Unspecified] puts it at the side of its own letters.
 */
@Composable
internal fun style(size: TextUnit, color: Color, weight: FontWeight = FontWeight.Normal, align: TextAlign = TextAlign.Start): TextStyle {
    val start = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left
    return TextStyle(
        color = color, fontSize = size, fontWeight = weight, textAlign = if (align == TextAlign.Start) start else align,
        textDirection = TextDirection.Content, lineHeight = 1.375.em,
    )
}

/** @param size at the ordinary font size: the icon grows with the text next to it. */
@Composable
internal fun Icon(icon: ImageVector, size: Dp, color: Color, modifier: Modifier = Modifier, label: String? = null) =
    Image(icon, label, modifier.size(scaled(size)), colorFilter = ColorFilter.tint(color))

/** A size that grows with the text, but not without a limit: the layout around it does not. */
@Composable
internal fun scaled(size: Dp): Dp = size * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)

/** The TruSend mark: the avatar of the AI. Its identity is ours, not the organization's. */
@Composable
internal fun BotMark(size: Dp, modifier: Modifier = Modifier) {
    val look = LocalLook.current
    Box(modifier.size(size).background(look.palette.muted, CircleShape), Alignment.Center) {
        Image(painterResource(ai.trusend.sdk.R.drawable.trusend_logo), null, Modifier.size(size * 0.56f), colorFilter = ColorFilter.tint(look.palette.ink))
    }
}

/** A picture by address: `null` while it is on its way or if it did not come. */
@Composable
internal fun picture(url: String?): State<ImageBitmap?> = produceState(url?.let(Images::cached)?.asImageBitmap(), url) {
    value = url?.let { Images.load(it) }?.asImageBitmap()
}

@Composable
internal fun Picture(url: String?, label: String?, modifier: Modifier = Modifier, scale: ContentScale = ContentScale.Crop, empty: @Composable () -> Unit = {}) {
    val image by picture(url)
    Box(modifier, Alignment.Center) {
        image?.let { Image(it, label, Modifier.matchParentSize(), contentScale = scale) } ?: empty()
    }
}

/** A round face: a picture, without it the first letter of the name. */
@Composable
internal fun Avatar(name: String, url: String?, size: Dp, modifier: Modifier = Modifier) {
    val palette = LocalLook.current.palette
    // The name stands next to it: TalkBack does not spell the letter.
    Picture(url, null, modifier.size(size).clip(CircleShape).background(palette.muted).clearAndSetSemantics { }) {
        val letter = name.trim().let { if (it.isEmpty()) "" else it.substring(0, it.offsetByCodePoints(0, 1)).uppercase() }
        if (letter.isEmpty()) {
            Icon(Icons.Person, size * 0.5f, palette.mutedInk)
        } else {
            // A picture of a letter, not a text: it does not grow out of its circle.
            val points = with(LocalDensity.current) { (size * 0.42f).toSp() }
            BasicText(letter, style = TextStyle(color = palette.mutedInk, fontSize = points, fontWeight = FontWeight.Medium))
        }
    }
}

/** A tap without a ripple: the pressed thing dims, as in the widget. The finger gets at least 44 dp. */
@Composable
internal fun Modifier.tap(label: String? = null, enabled: Boolean = true, role: Role = Role.Button, onTap: () -> Unit): Modifier {
    val touches = remember { MutableInteractionSource() }
    val pressed by touches.collectIsPressedAsState()
    return this.alpha(if (pressed) 0.6f else 1f).clickable(touches, indication = null, enabled = enabled, onClickLabel = label, role = role, onClick = onTap)
}

@Composable
internal fun IconButton(icon: ImageVector, label: String, modifier: Modifier = Modifier, size: Dp = 20.dp, color: Color = LocalLook.current.palette.ink, onTap: () -> Unit) {
    Box(modifier.size(44.dp).tap(onTap = onTap).semantics { contentDescription = label }, Alignment.Center) { Icon(icon, size, color) }
}

internal enum class ButtonKind { PRIMARY, TONAL, OUTLINE }

/**
 * @param spoken what TalkBack says instead of [text].
 * @param address the real one of a link, see [LinkName].
 */
@Composable
internal fun TextButton(
    text: String, modifier: Modifier = Modifier, kind: ButtonKind = ButtonKind.PRIMARY, enabled: Boolean = true, busy: Boolean = false,
    capsule: Boolean = false, isLink: Boolean = false, icon: ImageVector? = null, inset: Dp = 14.dp, spoken: String? = null, address: String? = null,
    onTap: () -> Unit,
) {
    val look = LocalLook.current
    val palette = look.palette
    val shape = if (capsule) CircleShape else RoundedCornerShape(Radius.control)
    val (fill, ink) = when (kind) {
        ButtonKind.PRIMARY -> look.accent to look.onAccent
        ButtonKind.TONAL -> palette.muted to palette.ink
        ButtonKind.OUTLINE -> Color.Transparent to palette.ink
    }
    // The button is 36 high like the widget's, the finger gets 44.
    Box(
        modifier.defaultMinSize(minWidth = 44.dp, minHeight = 44.dp).alpha(if (enabled || busy) 1f else 0.5f).tap(enabled = enabled && !busy, onTap = onTap)
            .semantics { if (spoken != null) contentDescription = spoken },
        Alignment.Center, propagateMinConstraints = true,
    ) {
        Box(Modifier.padding(vertical = 4.dp), Alignment.Center, propagateMinConstraints = true) {
            Row(
                Modifier.heightIn(min = 36.dp).background(fill, shape)
                    .then(if (kind == ButtonKind.OUTLINE) Modifier.border(1.dp, palette.input, shape) else Modifier).padding(horizontal = inset, vertical = 6.dp),
                Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
            ) {
                if (busy) Spinner(14.dp, ink) else if (icon != null) Icon(icon, 14.dp, ink)
                LinkName(LinkLabel.Name(text, address), Modifier.weight(1f, fill = false).then(if (spoken == null) Modifier else Modifier.clearAndSetSemantics { }), ink, TextAlign.Center, lines = 5)
                if (isLink) Icon(Icons.Open, 14.dp, ink)
            }
        }
    }
}

/** A text that acts like a button. */
@Composable
internal fun LinkText(text: String, modifier: Modifier = Modifier, size: TextUnit = 12.sp, color: Color = LocalLook.current.palette.ink, onTap: () -> Unit) {
    Box(modifier.heightIn(min = 32.dp).tap(onTap = onTap), Alignment.Center) {
        BasicText(text, style = style(size, color, FontWeight.Medium).copy(textDecoration = TextDecoration.Underline))
    }
}

@Composable
internal fun Spinner(size: Dp, color: Color, modifier: Modifier = Modifier) {
    val turn = rememberInfiniteTransition(label = "spinner")
        .animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "turn")
    Canvas(modifier.size(size).graphicsLayer { rotationZ = turn.value }) {
        val line = this.size.minDimension / 9
        drawArc(
            color, startAngle = 0f, sweepAngle = 270f, useCenter = false, topLeft = Offset(line / 2, line / 2),
            size = Size(this.size.width - line, this.size.height - line),
            style = Stroke(line, cap = StrokeCap.Round),
        )
    }
}

/** Three "typing" dots that rise and darken in turn. */
@Composable
internal fun TypingDots(modifier: Modifier = Modifier, color: Color = LocalLook.current.palette.mutedInk) {
    val still = LocalStill.current
    val wave = rememberInfiniteTransition(label = "typing")
    Row(modifier.padding(vertical = 4.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
        repeat(3) { index ->
            val phase = wave.animateFloat(
                0f, 0f,
                infiniteRepeatable(
                    keyframes {
                        durationMillis = 1200
                        0f at 0
                        1f at 300
                        0f at 600
                    },
                    initialStartOffset = StartOffset(index * 160),
                ),
                label = "dot",
            )
            Box(
                Modifier.size(6.dp).graphicsLayer {
                    alpha = 0.35f + 0.65f * phase.value
                    translationY = if (still) 0f else -3.dp.toPx() * phase.value
                }.background(color, CircleShape),
            )
        }
    }
}

/** Status dot; the pulsing one is about something happening right now. */
@Composable
internal fun Dot(color: Color, modifier: Modifier = Modifier, pulses: Boolean = false) {
    val alpha = if (!pulses || LocalStill.current) null else rememberInfiniteTransition(label = "dot").animateFloat(1f, 0.35f, infiniteRepeatable(tween(1000), RepeatMode.Reverse), label = "pulse")
    Box(modifier.size(6.dp).graphicsLayer { this.alpha = alpha?.value ?: 1f }.background(color, CircleShape))
}

/** A state badge: a muted capsule with a dot. */
@Composable
internal fun Pill(text: String, dot: Color, modifier: Modifier = Modifier, pulses: Boolean = false) {
    Row(modifier.background(LocalLook.current.palette.muted, CircleShape).padding(horizontal = 8.dp, vertical = 2.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Dot(dot, pulses = pulses)
        Label(text, size = 12.sp, weight = FontWeight.Medium)
    }
}

/** One soft shadow per object, the border only outside. */
@Composable
internal fun Modifier.surface(shape: Shape, fill: Color, border: Color? = LocalLook.current.palette.border): Modifier {
    val shade = Color.Black.copy(alpha = 0.2f)
    return this.shadow(1.dp, shape, clip = false, ambientColor = shade, spotColor = shade).background(fill, shape)
        .then(if (border == null) Modifier else Modifier.border(1.dp, border, shape))
}

/** A card under the feed: the pre-chat form, the transcript, the rating, the question about storage. */
@Composable
internal fun FormCard(
    icon: ImageVector?, title: String, modifier: Modifier = Modifier, isDone: Boolean = false, align: TextAlign = TextAlign.Start, onClose: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val look = LocalLook.current
    Column(
        modifier.fillMaxWidth().surface(RoundedCornerShape(Radius.card), look.palette.muted).padding(12.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
            if (isDone) {
                Box(Modifier.size(20.dp).background(look.palette.ink, CircleShape), Alignment.Center) { Icon(Icons.Check, 12.dp, look.palette.canvas) }
            } else if (icon != null) {
                Icon(icon, 16.dp, look.palette.mutedInk, Modifier.padding(top = 2.dp))
            }
            Label(title, Modifier.weight(1f), weight = FontWeight.Medium, align = align)
            if (onClose != null) {
                // The cross is small, the finger gets 44 without moving the title.
                Box(Modifier.size(20.dp)) {
                    IconButton(Icons.Close, look.l10n.text("common.close"), Modifier.align(Alignment.Center).overflow(44.dp), 14.dp, look.palette.mutedInk, onClose)
                }
            }
        }
        content()
    }
}

/** The view is [size] whatever its parent allows, centered on it. */
internal fun Modifier.overflow(size: Dp): Modifier = this.layout { measurable, constraints ->
    val view = measurable.measure(Constraints.fixed(size.roundToPx(), size.roundToPx()))
    val (width, height) = constraints.constrainWidth(view.width) to constraints.constrainHeight(view.height)
    layout(width, height) { view.place((width - view.width) / 2, (height - view.height) / 2) }
}

/** An error next to a field or under a button. */
@Composable
internal fun ErrorLine(text: String, modifier: Modifier = Modifier) {
    val palette = LocalLook.current.palette
    Row(modifier, Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
        Icon(Icons.Alert, 12.dp, palette.destructive)
        Label(text, size = 12.sp, color = palette.destructive)
    }
}

/** TalkBack says [text] when it appears. */
internal fun SemanticsPropertyReceiver.announces(text: String) {
    contentDescription = text
    liveRegion = LiveRegionMode.Polite
}

/** A view of no size that TalkBack reads [text] from. Once it is said the view has to go, or a swipe over the screen would come to it. */
@Composable
internal fun Announcer(text: String, onSaid: () -> Unit) {
    if (text.isEmpty()) return
    Box(Modifier.wrapContentSize(Alignment.TopStart).size(1.dp).semantics { announces(text) })
    LaunchedEffect(text) {
        delay(1_000)
        onSaid()
    }
}

/** "Nothing here" and "failed to load": an icon, a title, an explanation and a button. */
@Composable
internal fun Notice(icon: ImageVector?, title: String, modifier: Modifier = Modifier, text: String? = null, button: String? = null, onTap: () -> Unit = {}) {
    val palette = LocalLook.current.palette
    Column(modifier.padding(start = 24.dp, end = 24.dp, top = 32.dp, bottom = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        if (icon != null) Icon(icon, 24.dp, palette.mutedInk)
        Label(title, weight = FontWeight.Medium, align = TextAlign.Center)
        if (text != null) Label(text, color = palette.mutedInk, align = TextAlign.Center)
        if (button != null) TextButton(button, kind = ButtonKind.TONAL, onTap = onTap)
    }
}
