package ai.trusend.sdk

import ai.trusend.sdk.chat.ScreenSession
import ai.trusend.sdk.home.Route
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.net.toUri
import androidx.core.os.ConfigurationCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.IOException
import kotlinx.coroutines.launch

// What the fragments of the SDK share. Functions and not a base class: a public fragment cannot have an internal one.

/** The session of a screen outlives a rotation; it is a new one after the app has switched to another organization. */
internal inline fun <reified S : ScreenSession> Fragment.session(core: Core, crossinline make: () -> S): S {
    val provider = ViewModelProvider(this, viewModelFactory { initializer { make() } })
    val found = provider[S::class.java]
    if (found.core === core) return found
    viewModelStore.clear()
    return provider[S::class.java]
}

internal fun texts(context: Context) = ScreenSession.Texts(
    device = {
        val locales = ConfigurationCompat.getLocales(Resources.getSystem().configuration)
        List(locales.size()) { locales[it]?.toLanguageTag().orEmpty() }
    },
    dictionary = { language ->
        try {
            context.assets.open("trusend/strings/$language.json").use { it.readBytes().decodeToString() }
        } catch (_: IOException) {
            null
        }
    },
)

internal fun Fragment.screen(content: @Composable () -> Unit): View = ComposeView(requireContext()).apply {
    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
        // Before Android 9 a new window gives the focus to the first field, and the keyboard covers half of the
        // conversation. The container takes it instead; a screen reader does not see the container.
        isFocusableInTouchMode = true
        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    setContent(content)
}

internal fun Fragment.openLink(url: String) {
    val context = context ?: return
    viewLifecycleOwner.lifecycleScope.launch { openLink(context, url.toUri(), TruSend.onOpenUrl) }
}

/** Opens a screen next to this one, or over the app's own if the chat is a part of it. */
internal fun Fragment.show(route: Route) {
    val activity = requireActivity()
    if (activity is TruSendActivity) activity.show(this, route) else if (isResumed) activity.startActivity(TruSendActivity.intent(activity, route))
}
