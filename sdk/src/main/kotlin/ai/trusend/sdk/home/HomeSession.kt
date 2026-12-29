package ai.trusend.sdk.home

import ai.trusend.sdk.Core
import ai.trusend.sdk.L10n
import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.chat.ChatConfig
import ai.trusend.sdk.chat.ConversationRow
import ai.trusend.sdk.chat.Formats
import ai.trusend.sdk.chat.ScreenSession
import ai.trusend.sdk.chat.attempt
import ai.trusend.sdk.rsocket.ConnectionSupervisor.Status
import ai.trusend.sdk.sync.Destination
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import kotlinx.coroutines.launch

/** Home and the list of conversations without their views. */
internal class HomeSession(core: Core, texts: Texts) : ScreenSession(core, texts) {
    /** @property isSynced the server has said which conversations there are. */
    class Inbox(val rows: List<ConversationRow> = emptyList(), val isSynced: Boolean = false)

    var inbox by mutableStateOf(Inbox())
        private set

    /** The first articles of the Help Center; empty while they are on their way and if they did not come. */
    var articles by mutableStateOf(emptyList<HelpArticle>())
        private set

    /** The connection failed before the first list arrived. Between the attempts it flickers, this does not. */
    var isStuck by mutableStateOf(false)
        private set

    /** The app screen under the SDK: some starters are meant for a part of the app only. */
    var place by mutableStateOf(core.appContext.screen)
        private set

    /** The starter whose target is being checked. */
    var opening by mutableStateOf<Starter?>(null)
        private set

    /** A screen to open. The view takes the request off. */
    var next by mutableStateOf<Route?>(null)

    private var collections: List<HelpCollection>? = null
    private var isShown = false

    /** The knowledge base is asked once per appearance: an empty or a broken one is not asked again and again. */
    private var hasAsked = false

    fun appeared() {
        isShown = true
        hasAsked = false
        place = core.appContext.screen
        core.refreshConversations()
        reload()
    }

    fun disappeared() {
        isShown = false
    }

    override fun forgetVisitor() {
        inbox = Inbox()
    }

    override suspend fun update() {
        if (!isShown) return // it is read again when it comes back
        core.read { Inbox(ConversationRow.all(this), isSynced) }?.let { inbox = it }
        when (core.status) {
            Status.Waiting, Status.Exhausted, is Status.Refused -> isStuck = !inbox.isSynced
            Status.Open -> if (inbox.isSynced) isStuck = false
            else -> Unit
        }
        loadArticles()
    }

    private fun loadArticles() {
        if (hasAsked || !config.showSearch || articles.isNotEmpty()) return
        hasAsked = true
        scope.launch {
            // Home is silent about a broken knowledge base: the block is not there, the way to the Help Center is.
            val found = attempt { core.collections() }.also { collections = it }.orEmpty()
            articles = HelpCollection.firstArticles(found, FIRST_ARTICLES).ifEmpty { attempt { core.articles() }?.articles.orEmpty().take(FIRST_ARTICLES) }
        }
    }

    /** Until the list has arrived the chat chooses the conversation itself. */
    fun newConversation(): Route = Route.Chat(if (!inbox.isSynced) null else if (inbox.rows.isEmpty()) Destination.First else Destination.New(UUID.randomUUID().toString()))

    /**
     * An article and a collection are checked first: the dashboard may name one that is gone, and then the chat opens with
     * the text of the starter. Without a network the target opens anyway and says so itself.
     */
    fun open(starter: Starter) {
        if (opening != null) return
        val chat = Route.Chat(prefill = starter.text)
        when (val action = starter.action) {
            Starter.Action.Chat, is Starter.Action.Link -> next = chat
            is Starter.Action.Article -> check(starter, chat, Route.Article(action.slug)) { core.peek(action.slug) }
            is Starter.Action.Collection -> check(starter, chat, Route.Help(action.slug)) {
                val all = collections ?: core.collections().also { collections = it }
                if (all.none { it.slug == action.slug }) throw ApiException.Refused(200, null, "COLLECTION_NOT_FOUND")
            }
        }
    }

    private fun check(starter: Starter, spare: Route, target: Route, request: suspend () -> Unit) {
        opening = starter
        scope.launch {
            val route = try {
                request()
                target
            } catch (error: ApiException) {
                if (error.isGone) spare else target
            } finally {
                opening = null
            }
            if (isShown) next = route
        }
    }

    companion object {
        const val FIRST_ARTICLES = 3
        const val FIRST_CONVERSATIONS = 3
    }
}

/**
 * Who will answer and how soon, a line per thought.
 *
 * @property presence the color of the dot on the company's mark; `null` without one.
 */
internal data class HomeStatus(val lines: List<String> = emptyList(), val presence: ChatConfig.Availability? = null) {
    companion object {
        fun of(config: ChatConfig, l10n: L10n, formats: Formats): HomeStatus {
            if (!config.isLoaded || config.minimalHeader) return HomeStatus()
            if (config.aiEnabled && !config.aiPaused) return HomeStatus(listOf(l10n.text("ai.status.subtitle")), ChatConfig.Availability.ONLINE)
            // The operator's own subtitle says the same in their words.
            val replies = formats.replyTime(config.replyTime.takeIf { config.homeSubtitle == null })?.let { l10n.text("home.replyTime", it) }
            val lines = when (config.availability) {
                ChatConfig.Availability.ONLINE -> listOfNotNull(l10n.text("home.presence.online"), replies)
                ChatConfig.Availability.IN_HOURS -> listOfNotNull(replies)
                ChatConfig.Availability.AWAY -> listOf(config.nextOpenAt?.let(formats::backAt) ?: l10n.text("home.presence.offline"))
            }
            return HomeStatus(lines, config.availability)
        }
    }
}

internal fun greeting(config: ChatConfig, l10n: L10n): String =
    config.welcomeMessage ?: config.companyName?.let { l10n.text("home.welcome.titleCompany", it) } ?: l10n.text("home.welcome.title")

/** The team is away and AI does not answer either; `null` otherwise. */
internal fun awayNote(config: ChatConfig, l10n: L10n): String? {
    if (!config.isLoaded || config.availability != ChatConfig.Availability.AWAY || (config.aiEnabled && !config.aiPaused)) return null
    // The operator's text has no translations: in another script it would stand on every visitor's screen.
    return config.offlineMessage?.takeIf { Script.isWritten(it, l10n.language) } ?: l10n.text("home.presence.away")
}
