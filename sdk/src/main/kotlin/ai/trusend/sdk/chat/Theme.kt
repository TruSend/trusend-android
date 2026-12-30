package ai.trusend.sdk.chat

import ai.trusend.sdk.L10n
import ai.trusend.sdk.TruSendTheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import java.util.Locale

/**
 * Tokens of the widget design system, light and dark: the chat in the app is the same product as the widget on the site.
 * System colors are not used on the chat screen.
 */
internal class Palette private constructor(
    val isDark: Boolean,
    val canvas: Color, val ink: Color, val card: Color, val primary: Color, val muted: Color, val mutedInk: Color, val border: Color,
    /** Field border. */
    val input: Color,
    val destructive: Color, val online: Color, val offline: Color, val warning: Color, val info: Color,
) {
    companion object {
        private fun hsl(h: Float, s: Float, l: Float) = Color.hsl(h, s / 100, l / 100)

        val light = Palette(
            isDark = false, canvas = hsl(240f, 5f, 96f), ink = hsl(240f, 10f, 3.9f), card = hsl(0f, 0f, 100f), primary = hsl(240f, 5.9f, 10f),
            muted = hsl(240f, 5f, 92f), mutedInk = hsl(240f, 3.8f, 35f), border = hsl(240f, 6f, 91f), input = hsl(240f, 5.9f, 56f),
            destructive = hsl(0f, 72f, 42f), online = hsl(142f, 76f, 36f), offline = hsl(0f, 0f, 45f), warning = hsl(45f, 93f, 35f), info = hsl(221f, 83f, 40f),
        )
        val dark = Palette(
            isDark = true, canvas = hsl(240f, 10f, 3.9f), ink = hsl(0f, 0f, 98f), card = hsl(240f, 8f, 9f), primary = hsl(0f, 0f, 98f),
            muted = hsl(240f, 3.7f, 15.9f), mutedInk = hsl(240f, 5f, 64.9f), border = hsl(240f, 5f, 15f), input = hsl(240f, 5f, 46f),
            destructive = hsl(0f, 84f, 60f), online = hsl(142f, 76f, 50f), offline = hsl(0f, 0f, 60f), warning = hsl(45f, 93f, 47f), info = hsl(221f, 83f, 53f),
        )
    }
}

/** Whether the chat is dark: the app's choice, then the dashboard's; `null` leaves it to the device. */
internal fun TruSendTheme.isDark(dashboard: String?): Boolean? = when (if (this == TruSendTheme.SYSTEM) dashboard?.uppercase(Locale.ROOT) else name) {
    "LIGHT" -> false
    "DARK" -> true
    else -> null
}

internal object Radius {
    val mark = 8.dp
    val control = 10.dp
    val card = 12.dp
    val bubble = 18.dp

    /** Bubble corner on the side of a group neighbor. */
    val joint = 6.dp
}

/** Brand colors from the dashboard over [Palette], and the texts of the chosen language. */
internal class Look(val palette: Palette, primaryColor: String?, messageColor: String?, val l10n: L10n) {
    private val brand = color(primaryColor) ?: palette.primary

    /** Buttons and icons. */
    val accent: Color = visible(brand)
    val onAccent: Color = textOn(accent)

    /** Visitor bubble. */
    val ownBubble: Color = visible(color(messageColor) ?: brand)
    val onOwnBubble: Color = textOn(ownBubble)

    /** A brand nearly merged with the background (black on the dark theme) gives way to the text color. */
    private fun visible(brand: Color): Color = if (contrast(brand, palette.canvas) < 1.5f) palette.ink else brand

    companion object {
        /** `#RGB` and `#RRGGBB`. */
        fun color(hex: String?): Color? {
            var digits = hex?.trim()?.removePrefix("#") ?: return null
            if (digits.length == 3) digits = digits.map { "$it$it" }.joinToString("")
            if (digits.length != 6 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            return Color(0xFF000000 or digits.toLong(16))
        }

        /** WCAG 2. */
        fun contrast(a: Color, b: Color): Float {
            val (one, other) = a.luminance() to b.luminance()
            return (maxOf(one, other) + 0.05f) / (minOf(one, other) + 0.05f)
        }

        /** White or black, whichever has more contrast with the background. */
        fun textOn(background: Color): Color = if (contrast(background, Color.White) >= contrast(background, Color.Black)) Color.White else Color.Black
    }
}

internal val LocalLook = staticCompositionLocalOf<Look> { error("no look") }
