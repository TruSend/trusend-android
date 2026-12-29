package ai.trusend.sdk.chat

import android.graphics.Rect
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val LocalFormats = staticCompositionLocalOf<Formats> { error("no formats") }

/**
 * The colors, the texts and the direction of a screen.
 *
 * @param onLook the colors have changed: the icons of the system bars follow them.
 */
@Composable
internal fun Themed(session: ScreenSession, onLook: (isDark: Boolean) -> Unit, content: @Composable () -> Unit) {
    val (config, l10n) = session.config to session.l10n
    val isDark = when (config.theme?.uppercase()) {
        "LIGHT" -> false
        "DARK" -> true
        else -> isSystemInDarkTheme()
    }
    val context = LocalContext.current
    val look = remember(isDark, config, l10n) { Look(if (isDark) Palette.dark else Palette.light, config.primaryColor, config.messageColor, l10n) }
    LaunchedEffect(isDark) { onLook(isDark) }
    CompositionLocalProvider(
        LocalLook provides look, LocalFormats provides remember(l10n) { Formats(l10n, DateFormat.is24HourFormat(context)) }, LocalStill provides isStill(),
        // The direction belongs to the language of the chat, not of the app around it.
        LocalLayoutDirection provides if (l10n.isRightToLeft) LayoutDirection.Rtl else LayoutDirection.Ltr, content = content,
    )
}

/**
 * The room the system bars and the keyboard take from this very view. The chat may be a part of the app's own screen:
 * below its toolbar the status bar covers nothing.
 */
@Composable
internal fun Covered(content: @Composable ColumnScope.(top: Dp, sides: PaddingValues, bottom: Dp, hasKeyboard: Boolean) -> Unit) {
    val density = LocalDensity.current
    val view = LocalView.current
    val window = view.rootView
    var bounds by remember { mutableStateOf<Rect?>(null) }
    val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val keyboard = WindowInsets.ime.getBottom(density)
    val place = bounds ?: Rect(0, 0, window.width, window.height)
    val ltr = LayoutDirection.Ltr
    with(density) {
        val top = maxOf(0, bars.getTop(density) - place.top).toDp()
        val bottom = maxOf(0, maxOf(bars.getBottom(density), keyboard) - (window.height - place.bottom)).toDp()
        val left = maxOf(0, bars.getLeft(density, ltr) - place.left).toDp()
        val right = maxOf(0, bars.getRight(density, ltr) - (window.width - place.right)).toDp()
        Column(Modifier.fillMaxSize().onGloballyPositioned { bounds = placeOf(view) }.background(LocalLook.current.palette.canvas)) {
            content(top, PaddingValues.Absolute(left = left, right = right), bottom, keyboard > bars.getBottom(density))
        }
    }
}

/** The place in the window from the layout alone: a screen is scaled while it opens, and nobody measures it again after. */
private fun placeOf(view: View) = Rect(0, 0, view.width, view.height).also { (view.rootView as ViewGroup).offsetDescendantRectToMyCoords(view, it) }

/** A hairline of the border color. */
@Composable
internal fun Line(modifier: Modifier = Modifier) = Spacer(modifier.fillMaxWidth().height(1.dp).background(LocalLook.current.palette.border))

/** The name is the product's and is not translated; TalkBack skips it. */
@Composable
internal fun Branding(modifier: Modifier = Modifier) {
    val muted = LocalLook.current.palette.mutedInk
    Column(modifier.fillMaxWidth().clearAndSetSemantics { }, horizontalAlignment = Alignment.CenterHorizontally) {
        Label(
            buildAnnotatedString {
                append("Powered by ")
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("TruSend") }
            },
            Modifier.padding(vertical = 8.dp).alpha(0.8f), 12.sp, muted,
        )
    }
}
