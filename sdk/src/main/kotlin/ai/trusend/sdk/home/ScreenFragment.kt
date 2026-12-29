package ai.trusend.sdk.home

import ai.trusend.sdk.TruSend
import ai.trusend.sdk.TruSendActivity
import ai.trusend.sdk.chat.ScreenHost
import ai.trusend.sdk.chat.ScreenSession
import ai.trusend.sdk.openLink
import ai.trusend.sdk.screen
import ai.trusend.sdk.session
import ai.trusend.sdk.show
import ai.trusend.sdk.texts
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.ScrollState
import androidx.fragment.app.Fragment

/** Every screen of [TruSendActivity] besides the chat: Home, the list of conversations, the Help Center, an article. */
internal class ScreenFragment : Fragment() {
    private var session: ScreenSession? = null

    /** Kept here and not in the view: the person comes back to the place they left. */
    private val scroll = ScrollState(0)
    private val route: Route get() = Route.read(arguments?.getString(Route.KEY))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val core = TruSend.core ?: return
        val texts = texts(requireContext().applicationContext)
        session = session(core) {
            when (val route = route) {
                is Route.Help -> HelpSession(core, texts, route.collection, route.isSearch)
                is Route.Article -> ArticleSession(core, texts, route.slug)
                else -> HomeSession(core, texts)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val session = session ?: return null
        val onLook = { isDark: Boolean -> (activity as TruSendActivity).applyLook(isDark) }
        return screen {
            when (session) {
                is HelpSession -> HelpScreen(session, scroll, host, onLook)
                is ArticleSession -> ArticleScreen(session, scroll, host, onLook)
                is HomeSession -> if (route == Route.Conversations) ConversationsScreen(session, scroll, host, onLook) else HomeScreen(session, scroll, host, onLook)
            }
        }
    }

    /** The socket is open while any screen of the SDK is: a conversation is there at once when the person gets to it. */
    override fun onStart() {
        super.onStart()
        val session = session ?: return
        session.core.chatDidAppear()
        session.applyConfig()
        (session as? HomeSession)?.appeared()
    }

    override fun onStop() {
        (session as? HomeSession)?.disappeared()
        session?.core?.chatDidDisappear()
        super.onStop()
    }

    private val host = object : ScreenHost {
        override val back = { (activity as TruSendActivity).back(this@ScreenFragment) }
        override val close = null

        override fun open(url: String) = openLink(url)
        override fun go(route: Route) = show(route)
    }
}
