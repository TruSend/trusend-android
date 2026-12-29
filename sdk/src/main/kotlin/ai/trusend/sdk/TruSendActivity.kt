package ai.trusend.sdk

import ai.trusend.sdk.home.Route
import ai.trusend.sdk.home.ScreenFragment
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.FragmentTransaction
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/** The screens of the SDK over the app's own, a stack of fragments: Home opened by [TruSend.present] and what is behind it. */
internal class TruSendActivity : FragmentActivity() {
    private val root: Route get() = Route.read(intent.getStringExtra(Route.KEY))

    /** There is a screen to go back to. */
    val isDeep: Boolean get() = supportFragmentManager.backStackEntryCount > 0

    override fun onCreate(savedInstanceState: Bundle?) {
        // Android restored the screen after it stopped the process, and the app does not configure the SDK at start.
        val core = TruSend.core
        enableEdgeToEdge()
        super.onCreate(if (core != null) savedInstanceState else null)
        if (core == null) {
            TruSend.log.error("the chat screen was restored before TruSend.configure: call it in Application.onCreate")
            return finish()
        }
        // Not the root of the window: Compose stops drawing in a direct child of it that is taken off, and Back in the middle of
        // a transition takes the previous screen off and puts it on again.
        setContentView(FragmentContainerView(this).apply { id = R.id.trusend_screens })
        if (savedInstanceState != null) return
        supportFragmentManager.beginTransaction().replace(R.id.trusend_screens, fragment(root)).commitNow()
        if (root == Route.Home && core.returnsToChat) push(Route.Chat(), FragmentTransaction.TRANSIT_NONE)
        // Opened by a notification: what `present` asks the server before it opens the chat has not been asked.
        if (root is Route.Chat) lifecycleScope.launch {
            if (core.chatAllowed()) return@launch
            TruSend.log.error("notification: chat closed, the server refused this client (${core.clientRefusal.loggedCode})")
            finish()
        }
    }

    /** A notification tapped while the SDK is on screen: its conversation opens here and not in one more window. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val route = Route.read(intent.getStringExtra(Route.KEY)) as? Route.Chat ?: return
        val front = supportFragmentManager.findFragmentById(R.id.trusend_screens)
        if (front is TruSendChatFragment) front.open(route) else push(route)
    }

    private fun fragment(route: Route): Fragment {
        val fragment = if (route is Route.Chat) TruSendChatFragment() else ScreenFragment()
        fragment.arguments = Bundle().apply { putString(Route.KEY, route.write()) }
        return fragment
    }

    /** A screen that is leaving still gets taps: the second one of a quick pair does nothing. */
    private fun isOpen(screen: Fragment) = !supportFragmentManager.isStateSaved && supportFragmentManager.findFragmentById(R.id.trusend_screens) === screen

    /** A place that is already behind the current screen is returned to and not opened once more. */
    fun show(from: Fragment, route: Route) {
        val manager = supportFragmentManager
        if (!isOpen(from)) return
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        val name = route.write()
        when {
            route is Route.Chat || route is Route.Article -> push(route)
            route == root -> manager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
            (0 until manager.backStackEntryCount).any { manager.getBackStackEntryAt(it).name == name } -> manager.popBackStack(name, 0)
            else -> push(route)
        }
        manager.executePendingTransactions()
    }

    private fun push(route: Route, motion: Int = FragmentTransaction.TRANSIT_FRAGMENT_OPEN) {
        supportFragmentManager.beginTransaction().setReorderingAllowed(true).setTransition(motion).replace(R.id.trusend_screens, fragment(route)).addToBackStack(route.write().takeUnless { route is Route.Chat }).commit()
    }

    fun back(from: Fragment) {
        if (isOpen(from)) onBackPressedDispatcher.onBackPressed()
    }

    /** The icons of the system bars are read against the colors of the chat, not of the device theme. */
    fun applyLook(isDark: Boolean) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightStatusBars = !isDark
        bars.isAppearanceLightNavigationBars = !isDark
    }

    companion object {
        fun intent(context: Context, route: Route = Route.Home): Intent = Intent(context, TruSendActivity::class.java).putExtra(Route.KEY, route.write())
    }
}
