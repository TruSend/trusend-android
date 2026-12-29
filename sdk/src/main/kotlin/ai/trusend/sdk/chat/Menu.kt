package ai.trusend.sdk.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

/**
 * @property isOn a switch or a choice; `null` is a plain action.
 * @property detail stands at the end of the line, muted.
 * @property news what is new behind it, said by a screen reader; the title is bold then.
 * @property startsGroup a line above it.
 */
internal class MenuItem(
    val title: String, val icon: ImageVector? = null, val isOn: Boolean? = null, val isDangerous: Boolean = false, val detail: String? = null, val news: String? = null,
    val startsGroup: Boolean = false, val onTap: () -> Unit,
)

/** Next to the view it is declared in: below it if there is room, otherwise above, and never past the edge of the screen. */
private class Beside(private val atEnd: Boolean, private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val right = atEnd == (layoutDirection == LayoutDirection.Ltr)
        val x = if (right) anchorBounds.right - popupContentSize.width else anchorBounds.left
        val below = anchorBounds.bottom + gap
        val above = anchorBounds.top - gap - popupContentSize.height
        val y = if (below + popupContentSize.height + gap <= windowSize.height || above < gap) below else above
        return IntOffset(
            x.coerceIn(gap, maxOf(gap, windowSize.width - popupContentSize.width - gap)), y.coerceIn(gap, maxOf(gap, windowSize.height - popupContentSize.height - gap)),
        )
    }
}

/** @param top a row above the items: quick reactions. */
@Composable
internal fun Menu(items: List<MenuItem>, atEnd: Boolean, onClose: () -> Unit, top: (@Composable () -> Unit)? = null) {
    val palette = LocalLook.current.palette
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    Popup(Beside(atEnd, gap), onClose, PopupProperties(focusable = true)) {
        Column(
            Modifier.width(IntrinsicSize.Max).widthIn(min = 200.dp, max = 320.dp).surface(RoundedCornerShape(Radius.card), palette.card)
                .verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
        ) {
            top?.invoke()
            for (item in items) {
                val ink = if (item.isDangerous) palette.destructive else palette.ink
                if (item.startsGroup) Line(Modifier.padding(vertical = 4.dp))
                Row(
                    Modifier.fillMaxWidth().tap(role = if (item.isOn == null) Role.Button else Role.Checkbox) {
                        onClose()
                        item.onTap()
                    }.semantics {
                        if (item.isOn != null) toggleableState = ToggleableState(item.isOn)
                        if (item.news != null) stateDescription = item.news
                    }.heightIn(min = 44.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                ) {
                    if (item.icon != null) Icon(item.icon, 18.dp, if (item.isDangerous) palette.destructive else palette.mutedInk)
                    Label(item.title, Modifier.weight(1f), color = ink, weight = if (item.news != null) FontWeight.SemiBold else FontWeight.Normal, lines = if (item.detail == null) Int.MAX_VALUE else 1)
                    if (item.detail != null) Label(item.detail, size = 12.sp, color = palette.mutedInk, lines = 1)
                    if (item.isOn == true) Icon(Icons.Check, 16.dp, ink) else if (item.isOn == false) Spacer(Modifier.size(16.dp))
                }
            }
        }
    }
}

/** A view with a menu that a tap opens. */
@Composable
internal fun MenuAnchor(isOpen: Boolean, items: List<MenuItem>, atEnd: Boolean, onClose: () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier) {
        content()
        if (isOpen) Menu(items, atEnd, onClose)
    }
}
