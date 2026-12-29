package ai.trusend.sdk.chat

import ai.trusend.sdk.Core
import ai.trusend.sdk.L10n
import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.api.OrgConfig
import ai.trusend.sdk.home.Route
import ai.trusend.sdk.rsocket.RSocketException
import ai.trusend.sdk.sync.SyncException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What a screen can ask of the fragment around it. */
internal interface ScreenHost {
    /** `null`: the chat is a part of the app's own screen, and the way back is the app's. */
    val back: (() -> Unit)?

    /** Leaves the SDK at once; `null` where [back] does the same. */
    val close: (() -> Unit)?

    fun open(url: String)
    fun go(route: Route)
}

/**
 * What every screen of the SDK is made of besides its views: the organization's settings, the texts in its language and
 * the events of the core. A rotated screen gets the same session.
 *
 * Main thread only.
 */
internal abstract class ScreenSession(val core: Core, private val texts: Texts) : ViewModel() {
    /**
     * @param device the languages of the device, in order.
     * @param dictionary the interface texts of a language, `null` if there are none.
     */
    class Texts(val device: () -> List<String>, val dictionary: (String) -> String?)

    val scope = CoroutineScope(viewModelScope.coroutineContext + core.safety)

    var l10n by mutableStateOf(L10n(language(), texts.dictionary))
        private set
    var config by mutableStateOf(ChatConfig(core.config, l10n.language))
        private set
    private var appliedConfig: OrgConfig? = core.config
    private val listener: (Core.Event) -> Unit = { event ->
        if (event == Core.Event.VISITOR_CHANGED) forgetVisitor()
        reload()
    }

    init {
        core.listen(listener)
    }

    override fun onCleared() = core.unlisten(listener)

    private fun language(): String = L10n.choose(core.config, core.options.locale, texts.device())

    /** The device language may have changed while the screen was not shown. */
    fun applyConfig() {
        val language = language()
        if (core.config === appliedConfig && language == l10n.language) return
        appliedConfig = core.config
        if (language != l10n.language) {
            l10n = L10n(language, texts.dictionary)
            languageChanged()
        }
        config = ChatConfig(core.config, language)
    }

    protected open fun languageChanged() = Unit

    /** Everything that belongs to the previous visitor leaves the screen in the same step. */
    protected abstract fun forgetVisitor()

    private var reloading: Job? = null
    private var reloadAgain = false

    /** Reads the settings and the engine again. Several events in a row are one reading. */
    fun reload() {
        reloadAgain = true
        if (reloading?.isActive == true) return
        reloading = scope.launch {
            while (reloadAgain) {
                reloadAgain = false
                applyConfig()
                update()
            }
        }
    }

    protected open suspend fun update() = Unit
}

/** `null`: refused or no connection. */
internal suspend fun <T> attempt(work: suspend () -> T): T? = try {
    work()
} catch (_: RSocketException) {
    null
} catch (_: SyncException) {
    null
} catch (_: ApiException) {
    null
}
