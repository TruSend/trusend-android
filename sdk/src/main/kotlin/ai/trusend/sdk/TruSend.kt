package ai.trusend.sdk

import ai.trusend.sdk.push.Notifications
import ai.trusend.sdk.push.PushPayload
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.DrawableRes
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * @property locale Chat interface language, a BCP 47 tag. `null` follows the language settings of the TruSend
 *   dashboard: the device languages, unless a fixed one is chosen there.
 * @property notificationIcon The small icon of notifications, a white shape on a transparent background. `null` is a
 *   speech bubble.
 * @property theme Light or dark whatever the dashboard and the device say. [TruSendTheme.SYSTEM] leaves it to the
 *   dashboard, and with "system" chosen there, to the device.
 */
public class TruSendOptions(
    public val locale: String? = null,
    @param:DrawableRes @get:DrawableRes public val notificationIcon: Int? = null,
    public val theme: TruSendTheme = TruSendTheme.SYSTEM,
)

public enum class TruSendTheme { SYSTEM, LIGHT, DARK }

public enum class LogLevel { OFF, ERROR, INFO, DEBUG }

/** A log record. It never contains tokens, message text or email addresses. */
public class LogEntry internal constructor(public val date: Date, public val level: LogLevel, public val message: String)

/**
 * The SDK entry point.
 *
 * Call it from the main thread. A call from another thread is passed to the main one and takes effect a moment later.
 *
 * The SDK draws nothing over your app and keeps no connection open while the chat is off screen. The unread count of a
 * visitor who already has a conversation is asked for when the app comes to the screen, and the connection closes at once.
 */
public object TruSend {
    internal val log = Log()

    /** Read by the thread a notification comes on. */
    @Volatile
    internal var core: Core? = null

    internal val unread = MutableStateFlow(0)
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private var presenting: Job? = null

    /**
     * Call once in `Application.onCreate`: Android restores the chat screen on its own after it stopped your app in the
     * background, and that happens before any of your screens. For a new visitor it makes no network requests until the
     * chat is opened, except for recording a consent decision.
     */
    public fun configure(context: Context, appId: String, options: TruSendOptions = TruSendOptions()): Unit = onMain {
        if (core?.appId == appId) return@onMain
        core?.shutdown()
        unread.value = 0
        // Absent only in `Application.attachBaseContext`.
        val app = context.applicationContext ?: context
        val created = createCore(app, appId, options, log) { unread.value = it }
        core = created
        if (created == null) return@onMain
        watchNetwork(app) { if (core === created) created.networkAppeared() }
        watchForeground(app, created::setForeground)
    }

    /**
     * The user signed in to your app. The function returns a token issued by your backend; the SDK calls it again before
     * the token expires, on a background thread. `null` or an exception means there is no token right now: the user
     * stays signed in.
     */
    public fun identify(token: suspend () -> String?): Unit = configured("identify") { it.identify(token) }

    /** The user signed out. The next anonymous visitor will not see their conversations. */
    public fun logout(): Unit = configured("logout") { it.logout() }

    /**
     * The app screen the visitor is writing from. The agent sees it next to the message, and conversation starters limited
     * to certain pages are matched by this name.
     */
    public fun setScreen(name: String?): Unit = configured("setScreen") { it.setScreen(name) }

    /** Consent to storage. Without it the visitor starts from scratch after every app relaunch. */
    public fun setConsent(granted: Boolean): Unit = configured("setConsent") { it.setConsent(granted) }

    /**
     * Unread messages of the visitor. Updated while the chat is open, from the notifications passed to [handlePush], and
     * when the app comes to the screen, no more often than once in 5 minutes.
     */
    public val unreadCount: StateFlow<Int> = unread.asStateFlow()

    /**
     * The Firebase Cloud Messaging token of this device: pass it from `onNewToken` and at every start of the app, an
     * unchanged token makes no request. `null` means there is no token any more: the device gets no notifications. The
     * permission for notifications is requested by your app.
     */
    public fun setPushToken(token: String?): Unit = configured("setPushToken") {
        if (token != null && (token.isBlank() || token.length > 4096)) log.error("setPushToken: not a token, ignored") else it.setPushToken(token)
    }

    /**
     * Whether the message was sent by TruSend.
     *
     * @param data `RemoteMessage.data`.
     */
    public fun isTruSendPush(data: Map<String, String>): Boolean = PushPayload.from(data) != null

    /**
     * Shows the notification of a message from TruSend and updates [unreadCount]. A tap opens the conversation over the
     * first screen of your app. Call it right from `onMessageReceived`, on its thread: the notification is on screen by the
     * time the call returns, and after that Android may stop the app. A message that is not from TruSend is ignored.
     *
     * @param data `RemoteMessage.data`.
     */
    public fun handlePush(context: Context, data: Map<String, String>) {
        val push = PushPayload.from(data) ?: return
        val core = core ?: return log.error("handlePush: call TruSend.configure first")
        try {
            val texts = texts(context.applicationContext)
            val l10n = L10n(L10n.choose(core.config, core.options.locale, texts.device()), texts.dictionary)
            runBlocking {
                core.pushReceived(push) {
                    val isShown = Notifications.show(context.applicationContext, it, l10n.text("chat.title"), core.options.notificationIcon)
                    log.info(if (isShown) "push shown" else "push not shown: notifications are off for this app")
                }
            }
        } catch (error: Exception) {
            log.failure("handlePush: ${error.javaClass.name}")
        }
    }

    /**
     * A link tapped in the chat or in an article, on the main thread. Return `true` if your app opened it; otherwise the SDK opens the
     * browser. Only `http`, `https`, `mailto` and `tel` links get here.
     */
    @Volatile
    public var onOpenUrl: (suspend (Uri) -> Boolean)? = null

    /**
     * The "Add to cart" button on products in the chat, on the main thread. Your app adds the product, the SDK does not
     * know your cart; the button is busy meanwhile. Without a handler a product has an "Open" button.
     */
    @Volatile
    public var onAddToCart: (suspend (CartItem) -> AddToCartResult)? = null

    /**
     * Your app's cart, if it is a Shopify cart of the store connected to your organization: pass its identifier
     * (`gid://shopify/Cart/…?key=…`) after every change of the cart; `null` means there is no cart. The AI agent and your
     * team answer from what is really in it. The identifier is a secret: the SDK keeps it in memory and never writes it
     * to the log or to disk.
     */
    public fun setShopifyCart(cartId: String?): Unit = configured("setShopifyCart") { it.setShopifyCart(cartId) }

    /**
     * Opens the home screen over [activity], or the chat for a visitor who closed it in a conversation less than 30 minutes
     * ago. If the server refused this client (the SDK version is disabled, or the SDK is not on the plan), nothing
     * opens and the reason goes to the log.
     */
    public fun present(activity: Activity): Unit = configured("present") { core ->
        if (presenting?.isActive == true) return@configured
        presenting = scope.launch {
            if (!core.chatAllowed()) return@launch log.error("present: chat not opened, the server refused this client (${core.clientRefusal.loggedCode})")
            // The wait for the server may have outlived the screen.
            if (!activity.isFinishing && !activity.isDestroyed) activity.startActivity(TruSendActivity.intent(activity))
        }
    }

    public var logLevel: LogLevel
        get() = log.level
        set(value) {
            log.level = value
        }

    /** Every log record up to [logLevel]. Called on any thread. */
    public var onLog: ((LogEntry) -> Unit)?
        get() = log.sink
        set(value) {
            log.sink = value
        }

    private fun configured(call: String, action: (Core) -> Unit) = onMain {
        core?.let(action) ?: log.error("$call: call TruSend.configure first")
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }
}
