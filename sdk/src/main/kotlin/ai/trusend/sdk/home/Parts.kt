package ai.trusend.sdk.home

import ai.trusend.sdk.chat.Covered
import ai.trusend.sdk.chat.Icon
import ai.trusend.sdk.chat.IconButton
import ai.trusend.sdk.chat.Icons
import ai.trusend.sdk.chat.Label
import ai.trusend.sdk.chat.Line
import ai.trusend.sdk.chat.LocalLook
import ai.trusend.sdk.chat.Radius
import ai.trusend.sdk.chat.ScreenHost
import ai.trusend.sdk.chat.ScreenSession
import ai.trusend.sdk.chat.Spinner
import ai.trusend.sdk.chat.Themed
import ai.trusend.sdk.chat.announces
import ai.trusend.sdk.chat.surface
import ai.trusend.sdk.chat.tap
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * A screen that scrolls as a whole under its header.
 *
 * ponytail: the rows are not recycled. There are at most fifty conversations, and articles come twenty at a time.
 *
 * @param isCard the text of an article lies on the card color, not on the background.
 */
@Composable
internal fun Page(
    session: ScreenSession, scroll: ScrollState, onLook: (isDark: Boolean) -> Unit, header: @Composable RowScope.() -> Unit, isCard: Boolean = false,
    footer: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit,
) = Themed(session, onLook) {
    val palette = LocalLook.current.palette
    Covered { top, sides, bottom, hasKeyboard ->
        // The page goes on under the system bar; under the keyboard a field would hide.
        val isUnderBar = footer == null && !hasKeyboard
        Row(Modifier.background(palette.card).padding(top = top).padding(sides).fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically, content = header)
        Line()
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().then(if (isCard) Modifier.background(palette.card) else Modifier).padding(sides), Alignment.TopCenter) {
            // At least as tall as the screen: what is last on a short page stands at its bottom.
            Column(Modifier.verticalScroll(scroll).widthIn(max = COLUMN).fillMaxWidth().heightIn(min = maxHeight).padding(16.dp).padding(bottom = if (isUnderBar) bottom else 0.dp), Arrangement.spacedBy(16.dp), content = content)
        }
        if (footer != null) {
            Line()
            Box(Modifier.background(palette.card).fillMaxWidth().padding(sides), Alignment.Center) { Box(Modifier.widthIn(max = COLUMN).padding(horizontal = 16.dp, vertical = 8.dp)) { footer() } }
        }
        if (!isUnderBar) Spacer(Modifier.height(bottom).then(if (isCard || footer != null) Modifier.fillMaxWidth().background(palette.card) else Modifier))
    }
}

private val COLUMN = 640.dp

@Composable
internal fun RowScope.BackHeader(title: String, host: ScreenHost) {
    host.back?.let { IconButton(Icons.Back, LocalLook.current.l10n.text("nav.back"), Modifier.padding(start = 4.dp), onTap = it) }
    Label(title, Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 8.dp).semantics { heading() }, 16.sp, weight = FontWeight.Medium)
}

/** The border and one shadow belong to the card, a hairline stands between its rows, the rows have no fill of their own. */
@Composable
internal fun Card(rows: List<@Composable () -> Unit>) {
    Column(Modifier.fillMaxWidth().surface(RoundedCornerShape(Radius.card), LocalLook.current.palette.card)) {
        rows.forEachIndexed { index, row ->
            if (index > 0) Line(Modifier.padding(horizontal = 1.dp))
            row()
        }
    }
}

/** A row that leads somewhere. */
@Composable
internal fun LinkRow(
    title: String, modifier: Modifier = Modifier, detail: String? = null, weight: FontWeight = FontWeight.Medium, sign: ImageVector = Icons.Forward,
    isBusy: Boolean = false, leading: (@Composable () -> Unit)? = null, onTap: () -> Unit,
) {
    val palette = LocalLook.current.palette
    Row(modifier.fillMaxWidth().tap(enabled = !isBusy, onTap = onTap).heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        leading?.invoke()
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Label(title, weight = weight)
            if (detail != null) Label(detail, size = 12.sp, color = palette.mutedInk, lines = 2)
        }
        if (isBusy) Spinner(16.dp, palette.mutedInk) else Icon(sign, 16.dp, palette.mutedInk)
    }
}

@Composable
internal fun SectionTitle(text: String, modifier: Modifier = Modifier) =
    Label(text, modifier.fillMaxWidth().semantics { heading() }, 12.sp, LocalLook.current.palette.mutedInk, FontWeight.Medium)

@Composable
internal fun Waiting() {
    val look = LocalLook.current
    Box(Modifier.fillMaxWidth().padding(top = 48.dp), Alignment.Center) { Spinner(24.dp, look.palette.mutedInk, Modifier.semantics { announces(look.l10n.text("helpCenter.loading")) }) }
}
