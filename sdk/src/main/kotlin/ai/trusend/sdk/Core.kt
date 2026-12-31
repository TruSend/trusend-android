package ai.trusend.sdk

import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.api.ConsentSource
import ai.trusend.sdk.api.OrgConfig
import ai.trusend.sdk.api.PublicApi
import ai.trusend.sdk.auth.AuthRefusal
import ai.trusend.sdk.auth.Authenticator
import ai.trusend.sdk.auth.Store
import ai.trusend.sdk.auth.TokenProvider
import ai.trusend.sdk.chat.AnswerVerdicts
import ai.trusend.sdk.chat.ProactiveOpener
import ai.trusend.sdk.chat.TranslationState
import ai.trusend.sdk.chat.Uploads
import ai.trusend.sdk.home.AnswerFrame
import ai.trusend.sdk.home.Article
import ai.trusend.sdk.home.ArticlePage
import ai.trusend.sdk.home.HelpArticle
import ai.trusend.sdk.home.HelpCollection
import ai.trusend.sdk.push.PushDevice
import ai.trusend.sdk.push.PushLedger
import ai.trusend.sdk.push.PushPayload
import ai.trusend.sdk.rsocket.ConnectionSupervisor
import ai.trusend.sdk.rsocket.ConnectionSupervisor.Status
import ai.trusend.sdk.rsocket.RSocketConnection
import ai.trusend.sdk.rsocket.RSocketException
import ai.trusend.sdk.rsocket.Transport
import ai.trusend.sdk.sync.AppContext
import ai.trusend.sdk.sync.CartAdd
import ai.trusend.sdk.sync.Destination
import ai.trusend.sdk.sync.OutgoingMessage
import ai.trusend.sdk.sync.SyncEngine
import ai.trusend.sdk.sync.SyncException
import ai.trusend.sdk.triggers.Device
import ai.trusend.sdk.triggers.ProactiveSend
import ai.trusend.sdk.triggers.TriggerEngine
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything under the screens: sign-in, connection, synchronization and how they tie into the app.
 *
 * Main thread only. What lies below runs on [serial], a dispatcher with one thread at a time, so nothing there needs
 * locks, and the app's main thread neither parses nor encrypts.
 *
 * @param ready suspends until the storage can be read; the first command waits for it.
 * @param host where the app's own functions run: they may block.
 * @param phone the form factor, the language and the country of the device.
 * @param hideNotifications takes away the notification of one conversation, with `null` all of the SDK's.
 * @param eraseFiles removes the visitor's pictures and files, in memory and in the cache folder; `true` when the app has
 *   just started. Any thread.
 */
internal class Core(
    val appId: String,
    val options: TruSendOptions,
    private val log: Log,
    private val api: PublicApi,
    private val store: Store,
    val clock: Clock,
    private val serial: CoroutineDispatcher,
    host: CoroutineDispatcher,
    appContext: AppContext,
    private val makeTransport: () -> Transport,
    private val ready: suspend () -> Unit = {},
    private val onUnread: (Int) -> Unit = {},
    phone: () -> Device = ::Device,
    val hideNotifications: (chatId: Long?) -> Unit = {},
    private val eraseFiles: (isStart: Boolean) -> Unit = {},
) {
    enum class Event {
        /** Something a screen draws: the log, the outbox, the connection state. */
        CHANGED,

        /** Sent in the same step as a visitor change and again once the engine is empty. Hidden screens listen too. */
        VISITOR_CHANGED,
    }

    /** A failure inside the SDK is a line in the log and not a crash of the app. The text may carry data, so only where. */
    val safety = CoroutineExceptionHandler { _, error ->
        val place = error.stackTrace.firstOrNull { it.className.startsWith("ai.trusend") }
        // In a minified app the rest of the frame is different in every build: the same failure would look like a new one.
        log.failure("internal error: ${error.javaClass.name} at ${if (place?.fileName?.endsWith(".kt") == true) place else place?.className}")
    }
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + safety)
    private val background = CoroutineScope(SupervisorJob() + serial + safety)

    private val auth = Authenticator(appId, api, store, clock, CoroutineScope(SupervisorJob() + host))
    private val engine = SyncEngine(background, clock, log::info, log::report)
    private val supervisor = ConnectionSupervisor(background, clock, auth::token, makeTransport)
    private val device = PushDevice(appId, api, store, log, appContext.packageName.orEmpty(), appContext.appVersion) { options.locale ?: phone().language }

    /** This organization's: the log may have got another one's by the time an answer comes. */
    private val reports = log.reports

    /** Commands run strictly in order: "close, switch visitor, open" must not be interleaved. */
    private val commands = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val listeners = CopyOnWriteArraySet<(Event) -> Unit>()

    /** Typing and the live AI answer: events that are not stored. Whoever adds a listener removes it. */
    val ephemeral = CopyOnWriteArraySet<(UpdateEnvelope) -> Unit>()

    var config: OrgConfig? = null
        private set
    var status: Status = Status.Idle
        private set

    /** Nobody comes in without `identify`. Not the same as [status]: a new attempt hides the refusal until its answer. */
    private var isSignInRequired = false

    /** Unfinished text per conversation. Lives until the end of the launch: visitor text is not written to disk. */
    val drafts = HashMap<Destination, String>()
    val uploads = Uploads(this, main)
    val triggers: TriggerEngine = TriggerEngine(appId, api, log, clock, phone, main, serial, { consent == true }, ::storeChoices, ::changed)

    /**
     * Above zero while the engine still holds the previous visitor's conversations: from the switch until the engine is
     * emptied. A counter, since two switches may overlap.
     */
    private var forgetting = 0

    /** Grows on visitor change: an answer to what the previous visitor asked is dropped by it. */
    var visitorEpoch = 0
        private set

    /** Grows once per visitor change: what a screen holds from before it belongs to the previous visitor. */
    var inputEpoch = 0
        private set

    /** Read by the thread a notification comes on. */
    @Volatile private var visibleChats = 0
    private var unread = 0
    private var reportedFailures = emptySet<String>()

    fun shutdown() {
        enqueue {
            supervisor.close()
            background.cancel()
        }
        main.cancel()
    }

    fun listen(listener: (Event) -> Unit) {
        listeners += listener
    }

    fun unlisten(listener: (Event) -> Unit) {
        listeners -= listener
    }

    /** Something the core keeps for the screens is not the same any more. */
    fun changed() = notify(Event.CHANGED)

    private fun notify(event: Event) = listeners.forEach { it(event) }

    // region Screens

    fun chatDidAppear() {
        visibleChats += 1
        reconciliation?.cancel()
        // Availability and the look are read again at every opening of the chat. A move between the SDK's screens is not
        // an opening: the next one appears before the previous one is counted out.
        if (config == null || (visibleChats == 1 && !configIsFresh)) loadConfig()
        triggers.load()
        syncConnection()
        watchCart()
    }

    /** With a delay: a rotated screen or a move between two screens does not reopen the socket. */
    fun chatDidDisappear() {
        main.launch {
            delay(LEAVE_DELAY)
            visibleChats -= 1
            syncConnection()
        }
    }

    /** The connection lives only while the chat is on screen: an app in the background has no visible screens. */
    private fun syncConnection() {
        val wanted = visibleChats > 0
        enqueue {
            if (!wanted) return@enqueue supervisor.close()
            supervisor.open()
            if (supervisor.status.isStuck) supervisor.retry()
        }
    }

    private suspend fun reopen() {
        if (withContext(Dispatchers.Main.immediate) { visibleChats > 0 }) supervisor.open()
    }

    /** The visitor asks to try now: the pause between attempts is not waited out. */
    fun retry() = enqueue { supervisor.retry() }

    /** A logout made without a network reaches the server too. */
    fun networkAppeared() {
        retry()
        device.tellServer()
    }

    fun send(text: String, destination: Destination, replyTo: Long? = null, mediaId: Long? = null, proactive: ProactiveSend? = null) = enqueue {
        engine.send(text, destination, replyTo, mediaId, proactive)
        // After a sign-in refusal the token is requested again before the next send.
        if (supervisor.status.isStuck) supervisor.retry()
    }

    fun retry(messageId: String) = enqueue { engine.retry(messageId) }

    fun discard(messageId: String) = enqueue { engine.discard(messageId) }

    /**
     * What a screen draws, read from the engine in one step. `null` from a visitor change until the engine is emptied,
     * and when the visitor changed while it was being read: the engine still holds the previous person's then.
     */
    suspend fun <T : Any> read(block: SyncEngine.() -> T): T? {
        val epoch = visitorEpoch
        if (forgetting > 0) return null
        val found = withContext(serial) { engine.block() }
        return found.takeIf { epoch == visitorEpoch }
    }

    /** A request to the engine. An answer to what the previous visitor asked is [SyncException.Offline]. */
    suspend fun <T> ask(block: suspend SyncEngine.() -> T): T {
        val epoch = visitorEpoch
        if (forgetting > 0) throw SyncException.Offline
        val answer = withContext(serial) { engine.block() }
        if (epoch != visitorEpoch) throw SyncException.Offline
        return answer
    }

    suspend fun call(route: String, vararg fields: Pair<String, Any?>): JSONObject =
        ask { request(route, JSONObject().apply { for ((key, value) in fields) put(key, value) }) }

    fun signal(route: String, body: JSONObject) = enqueue { engine.signal(route, body) }

    /** See [Log.report]. */
    fun report(failure: String) = log.report(failure)

    /**
     * Saves the answers of a trigger form on the visitor's contact.
     *
     * @return what the visitor has to correct, `null` if the server has not answered. After any other refusal there is
     *   nothing to correct: the answers still go to the team as a message.
     */
    suspend fun collect(triggerId: Long, destination: Destination, answers: List<Pair<String, String>>): Map<String, String>? {
        // Ids and codes only: the values are the visitor's contacts.
        fun refused(code: String?, isCorrectable: Boolean = false) {
            val line = "trigger form $triggerId: not saved to the contact (${code.loggedCode})"
            // The visitor has something to correct: nothing is broken.
            if (isCorrectable) log.error(line) else log.failure(line)
        }
        if (answers.isEmpty()) return emptyMap()
        try {
            val chatId = ask { chatId(destination) }
            val items = JSONArray(answers.map { (id, value) -> JSONObject().put("fieldId", id).put("value", value) })
            val reply = call("chat.trigger.collect.submit", "chatId" to chatId, "triggerId" to triggerId, "answers" to items)
            val corrections = ProactiveOpener.corrections(reply, answers)
            if (!reply.flag("accepted")) refused(reply.text("errorCode"), corrections.isNotEmpty())
            return corrections
        } catch (error: SyncException) {
            if (error == SyncException.Offline) return null
            refused((error as? SyncException.Refused)?.code)
        } catch (error: RSocketException) {
            if (error !is RSocketException.Remote || error.error.gateway?.retryable == true) return null
            refused(error.error.gateway?.code)
        }
        return emptyMap()
    }

    /** The app has come to the screen or left it. */
    fun setForeground(isOnScreen: Boolean) {
        triggers.setForeground(isOnScreen)
        val isBack = isOnScreen && !this.isOnScreen
        this.isOnScreen = isOnScreen
        if (!isBack) return
        device.tellServer()
        enqueue(::reconcileIfDue)
    }

    // endregion
    // region Push notifications

    private val received = PushLedger(store)

    /** What is on disk about the device has been read. */
    private val isDeviceKnown = CompletableDeferred<Unit>()

    /** @param token `null`: this device gets no notifications any more. */
    fun setPushToken(token: String?) = enqueue {
        // On the queue the token neither overtakes a logout nor lags behind it; the request holds nobody there.
        val live = supervisor.connection
        background.launch { device.setToken(token, live) }
    }

    /**
     * Counts a notification that has come to the app and shows it unless there is a reason not to. Any thread.
     *
     * @param show called on the caller's thread. A logout may come at any moment of it: the notification is then taken
     *   away again.
     */
    suspend fun pushReceived(push: PushPayload, show: (PushPayload.Shown) -> Unit) {
        val present = departures
        if (push !is PushPayload.Shown) {
            return log.info("push skipped: unknown type or version")
        }
        val obstacle = withTimeoutOrNull(PUSH_PATIENCE) {
            isDeviceKnown.await()
            withContext(serial) {
                when {
                    device.isRemovalPending -> "the previous visitor's logout has not reached the server"
                    push is PushPayload.Message && !device.isRegistered -> "it is for a visitor who has left"
                    !received.insert(push.id) -> "a repeat"
                    else -> ""
                }
            }
        } ?: "the storage cannot be read yet"
        if (obstacle.isNotEmpty()) return log.info("push skipped: $obstacle")
        if (push !is PushPayload.Message) return show(push)
        if (push.unread != null) enqueue { if (present == departures) engine.noteUnread(push.chatId, push.unread) }
        // The reply is there already, or comes with the reconnect.
        if (visibleChats > 0) return log.info("push not shown: the chat is on screen")
        if (present == departures) show(push)
        // Shown after the logout had cleared the screen.
        if (present != departures) {
            hideNotifications(push.chatId)
            log.info("push not shown: the visitor has left")
        }
    }

    /** Grows when a person leaves: what came for them is neither counted nor left on screen. */
    @Volatile private var departures = 0

    private fun forgetNotifications() {
        departures += 1
        hideNotifications(null)
    }

    // endregion
    // region The unread count with the chat closed

    private var isOnScreen = false

    /** The visitor has had a conversation on this device: without it a launch makes no requests. */
    private var hadConversation = false

    /** In memory, as the count itself: every launch asks the server anew. */
    private var reconciledAt: Long? = null
    private var reconciliation: Job? = null

    /** The app came to the screen, or the user signed in. Runs on the command queue. */
    private suspend fun reconcileIfDue() {
        if (auth.isKnown) withContext(Dispatchers.Main.immediate) { reconcile() }
    }

    private fun reconcile() {
        // In the middle of a visitor change the token in memory is still the previous person's.
        if (forgetting > 0 || !hadConversation || !isOnScreen || visibleChats > 0 || clientRefusal != null || reconciliation?.isActive == true) return
        val now = clock.elapsed()
        if (reconciledAt.let { it != null && now - it < RECONCILE_INTERVAL }) return
        // Counted from the attempt: a failure is not repeated before the next occasion.
        reconciledAt = now
        val visitor = device.epoch
        reconciliation = main.launch {
            val chats = withTimeoutOrNull(RECONCILE_LIMIT) {
                // Only the config says that this client is refused: without it neither a socket nor a registration.
                if (chatAllowed(RECONCILE_LIMIT) && config != null) withContext(serial) { fetchPreviews(visitor)?.let(engine::reconcile) } else null
            }
            log.info(
                when {
                    chats != null -> "unread count synced: $chats conversations"
                    clientRefusal != null -> "unread count not synced: the server refused this client"
                    config == null -> "unread count not synced: no config"
                    else -> "unread count not synced"
                },
            )
            if (chats == 0) {
                hadConversation = false
                storeChoices()
            }
        }
    }

    /** The only connection while the chat is closed. Without a subscription to `updates`: the counts are all it is for. */
    private suspend fun fetchPreviews(visitor: Int): JSONObject? = try {
        val token = auth.token()
        val connection = RSocketConnection(makeTransport(), token, background, clock.elapsed)
        try {
            connection.start()
            coroutineScope {
                launch { device.register(connection, visitor) }
                parseObject(connection.request("chats.previews", JSONObject().put("limit", 50).encoded()).utf8())
            }
        } finally {
            connection.close()
        }
    } catch (_: AuthRefusal) {
        null
    } catch (_: ApiException) {
        null
    } catch (_: RSocketException) {
        null
    }

    // endregion
    // region Cart

    private var cartWatch: Job? = null

    /** @param id a secret: the log learns only whether there is one. */
    fun setShopifyCart(id: String?) {
        val cart = id?.ifEmpty { null }
        enqueue {
            engine.cart.binding.cart = cart
            // In this very step: a report queued next waits for the new binding.
            if (withContext(Dispatchers.Main.immediate) { visibleChats > 0 }) engine.cart.sync()
        }
        log.info("setShopifyCart: cart ${if (cart == null) "cleared" else "set"}")
    }

    /**
     * Runs the app's handler past the screen that asked for it: closing the chat neither stops the app halfway nor loses
     * the report about a product that is in the cart.
     *
     * @param add what the server learns if the app has added the product.
     */
    fun addToCart(item: CartItem, add: CartAdd, handler: suspend (CartItem) -> AddToCartResult): Deferred<AddToCartResult> = main.async {
        val result = try {
            handler(item)
        } catch (error: Exception) {
            ensureActive()
            log.error("onAddToCart: ${error.javaClass.name}")
            AddToCartResult.Failed()
        }
        if (result == AddToCartResult.Added) enqueue { engine.cart.add(add) }
        result
    }

    /** The cart is read again while the chat is on screen: the agent and the AI answer from what is in it now. */
    private fun watchCart() {
        if (cartWatch?.isActive == true) return
        cartWatch = main.launch {
            while (visibleChats > 0) {
                delay(CART_INTERVAL)
                if (visibleChats > 0) enqueue { engine.cart.sync() }
            }
        }
    }

    // endregion
    // region The visitor's choices

    /** Forms answered or closed in this launch: they do not come back. */
    val answeredForms = HashSet<String>()

    /** `null` until the visitor or the app has answered. */
    var consent: Boolean? = null
        private set

    /** The answer of the previous launches has been read: from now on `null` means there was none. */
    private var isConsentRead = false

    /** Error reports follow the organization's switch and the storage consent, as in the web widget. */
    private fun allowReports() {
        val answer = consent
        reports?.allow(if (answer == null && !isConsentRead) null else config?.allowsReports(answer))
    }

    /** The message sound: `null` until the visitor chooses. */
    var sound: Boolean? = null
        set(value) {
            field = value
            choicesChanged()
        }
    var translation = TranslationState()
        private set
    var verdicts = AnswerVerdicts()
        private set

    /** A choice was made: to the screens now, to disk only with consent. */
    fun choicesChanged() {
        storeChoices()
        notify(Event.CHANGED)
    }

    /** When the visitor was last seen in a conversation, wall clock; `null` after they left it for another screen. */
    private var inChatAt: Long? = null

    /** The app was closed in the middle of a conversation not long ago: the visitor returns there and not to Home. */
    val returnsToChat: Boolean get() = inChatAt?.let { clock.now() - it in 0 until RETURN_WINDOW } == true

    fun inChat(isOpen: Boolean) {
        inChatAt = if (isOpen) clock.now() else null
        storeChoices()
    }

    /** The values are taken when their turn comes: an app that gives consent at start calls this before they are read. */
    private fun storeChoices() = enqueue {
        val values = withContext(Dispatchers.Main.immediate) {
            mapOf(
                IN_CHAT to inChatAt?.toString(), SOUND to sound?.toString(), TRANSLATION to translation.stored, VERDICTS to verdicts.stored,
                TRIGGERS to triggers.stored, HAD_CONVERSATION to "yes".takeIf { hadConversation },
            )
        }
        for ((key, value) in values) store.set(key, value.takeIf { auth.consent })
    }

    private suspend fun loadChoices() {
        val (sound, translation, verdicts, inChat, shown) = listOf(SOUND, TRANSLATION, VERDICTS, IN_CHAT, TRIGGERS).map { key -> if (auth.consent) store.get(key) else null }
        val answer = if (auth.isDecided) auth.consent else null
        val hasTalked = auth.consent && store.get(HAD_CONVERSATION) != null
        withContext(Dispatchers.Main.immediate) {
            // Answered while the storage was being read: the answer is newer.
            if (consent == null) consent = answer
            isConsentRead = true
            allowReports()
            if (this@Core.sound == null && sound != null) this@Core.sound = sound == "true"
            if (!this@Core.translation.asked) this@Core.translation = TranslationState(translation)
            // After a logout these are the traces of the previous person.
            if (departures == 0) {
                this@Core.verdicts = AnswerVerdicts(verdicts)
                if (inChatAt == null) inChatAt = inChat?.toLongOrNull()
                hadConversation = hadConversation || hasTalked
            }
            triggers.restore(shown)
            // A chat opened before the answer was known has not asked for them.
            if (visibleChats > 0) triggers.load()
            notify(Event.CHANGED)
        }
    }

    // endregion
    // region Requests past the socket

    fun avatarUrl(userId: Long, version: Long): String = api.avatarUrl(appId, userId, version)

    suspend fun collections(): List<HelpCollection> = withContext(serial) { api.collections(appId) }

    suspend fun articles(cursor: String? = null): ArticlePage = withContext(serial) { api.articles(appId, cursor) }

    suspend fun search(query: String): List<HelpArticle> = withContext(serial) { api.search(appId, query) }

    /** An article asked for only to learn whether there is one; the screen that opens it takes this copy. */
    private var peeked: Pair<String, Article>? = null

    suspend fun peek(slug: String) {
        peeked = slug to withContext(serial) { api.article(appId, slug) }
    }

    suspend fun article(slug: String): Article {
        val ready = peeked?.takeIf { it.first == slug }?.second
        peeked = null
        val article = ready ?: withContext(serial) { api.article(appId, slug) }
        // Anonymous statistics: without a visitor id there is nobody to count.
        main.launch { withContext(serial) { auth.visitorId }?.let { api.articleViewed(appId, slug, it) } }
        return article
    }

    /** Votes of this launch: the article shows its own again. */
    val votes = HashMap<String, Boolean>()

    /** Whose vote it is without a visitor id: one until the visitor changes or the app is started again. */
    private var voter = UUID.randomUUID().toString()

    suspend fun rate(slug: String, isHelpful: Boolean, comment: String? = null) {
        val spare = voter
        withContext(serial) { api.rate(appId, slug, auth.visitorId ?: spare, isHelpful, comment) }
    }

    /** An AI answer about the articles. It costs money: only for a question the visitor has finished. */
    fun answer(question: String, language: String): Flow<AnswerFrame> = flow {
        for (fresh in listOf(false, true)) {
            try {
                return@flow emitAll(api.answer(appId, withContext(serial) { auth.token(fresh) }, question, language))
            } catch (_: AuthRefusal) {
                break
            } catch (error: ApiException) {
                if (error !is ApiException.Refused) return@flow emit(AnswerFrame.Error("network", retryable = true))
            }
        }
        emit(AnswerFrame.Error("not_signed_in", retryable = false))
    }

    /** The list of conversations is not updated by itself: it is asked for again when it comes on screen. */
    fun refreshConversations() = enqueue { engine.refreshPreviews() }

    private var translating = false

    /**
     * Translates what has no translation yet. One request at a time; the next draw of the screen asks for the rest.
     *
     * @param messages texts by message id, in feed order.
     */
    fun translate(chatId: Long, messages: List<Pair<Long, String>>, language: String) {
        val batch = if (translation.isOn && !translating) translation.batch(messages) else emptyMap()
        if (batch.isEmpty()) return
        val epoch = visitorEpoch
        translating = true
        main.launch {
            val answer = try {
                translated(chatId, batch, language, epoch)
            } catch (_: AuthRefusal) {
                null
            } catch (error: ApiException) {
                // The network may recover; a refusal will not: no translation until the end of the launch.
                if (epoch == visitorEpoch && error !is ApiException.Unavailable) {
                    log.error("translation refused: ${error.logged}")
                    translation.available = false
                }
                null
            } finally {
                translating = false
            }
            if (epoch != visitorEpoch) return@launch
            if (answer != null) translation.receive(answer, batch)
            if (answer != null || !translation.available) notify(Event.CHANGED)
        }
    }

    private suspend fun translated(chatId: Long, batch: Map<Long, String>, language: String, epoch: Int): Map<Long, String> {
        var (waits, fresh) = 0 to false
        while (true) {
            try {
                val token = withContext(serial) { auth.token(fresh) }
                // The visitor may have changed during a pause or while the token was issued: one person's messages do not
                // go out with another's token.
                if (epoch != visitorEpoch) throw CancellationException()
                return withContext(serial) { api.translate(appId, token, chatId, language, batch) }
            } catch (limited: ApiException.RateLimited) {
                val pause = limited.retryAfter
                if (pause == null || waits == 2) throw limited
                waits += 1
                delay(TranslationState.retryPause(pause))
            } catch (refused: ApiException.Refused) {
                if (refused.status != 401 || fresh) throw refused
                fresh = true
            }
        }
    }

    // endregion
    // region Visitor

    /**
     * The draft belongs to the person, not the device: the next visitor does not get it. An open screen forgets the
     * previous visitor in the same step, not on the next event from the socket.
     */
    private fun forgetVisitorInput(keepsText: Boolean = false) {
        if (!keepsText) {
            drafts.clear()
            background.launch { eraseFiles(false) }
            votes.clear()
            voter = UUID.randomUUID().toString()
            inputEpoch += 1
        }
        uploads.clear()
        answeredForms.clear()
        translation.forgetTexts()
        visitorEpoch += 1
        setUnread(0)
        notify(Event.VISITOR_CHANGED)
    }

    /**
     * The engine is empty from here on. A screen that read it between the switch and this moment got the previous
     * visitor's conversations: the second step makes it drop them.
     */
    private suspend fun engineForgot() = withContext(Dispatchers.Main.immediate) {
        visitorEpoch += 1
        forgetting -= 1
        if (forgetting == 0) device.visitorArrived()
        notify(Event.VISITOR_CHANGED)
    }

    fun identify(provider: TokenProvider) {
        forgetting += 1
        // There was no previous visitor: anonymous access is off, and the screen promised to keep the text until sign-in.
        forgetVisitorInput(keepsText = isSignInRequired)
        isSignInRequired = false
        triggers.visitorChanged(isIdentified = true)
        device.visitorChanged()
        val stopped = stopReconciliation()
        enqueue {
            stopped?.join()
            // The anonymous socket is closed before the switch: a message sent during the merge would stay with the
            // anonymous visitor.
            supervisor.close()
            engine.reset()
            auth.identify(provider)
            engineForgot()
            // Sign-in, the socket, the device: the last one is registered after SETUP.
            reopen()
            reconcileIfDue()
        }
        log.info("identify: visitor signed in")
    }

    fun logout() {
        forgetting += 1
        // A trace of the previous person. Signing in keeps it: the conversations stay theirs.
        verdicts = AnswerVerdicts()
        inChatAt = null
        forgetVisitorInput()
        // What outlives the process goes in the same step, not when the queue gets to it: an app killed right after
        // logout must not come back as the previous person.
        auth.eraseStoredVisitor()
        device.visitorLeft()
        hadConversation = false
        for (key in listOf(VERDICTS, IN_CHAT, TRIGGERS, HAD_CONVERSATION)) store.set(key, null)
        forgetNotifications()
        val stopped = stopReconciliation()
        enqueue {
            stopped?.join()
            supervisor.close()
            engine.reset()
            auth.logout()
            engineForgot()
            reopen()
        }
        triggers.visitorChanged(isIdentified = false, forget = true)
        log.info("logout")
    }

    /** A visitor change is a new occasion for it. */
    private fun stopReconciliation(): Job? {
        reconciledAt = null
        return reconciliation?.also { it.cancel() }
    }

    /** Among the rest, the screen the app has named. */
    var appContext = appContext
        private set

    fun setScreen(name: String?) {
        appContext = appContext.copy(screen = name)
        val context = appContext
        enqueue { engine.appContext = context }
    }

    private var consentRecord: Job? = null

    fun setConsent(granted: Boolean, source: ConsentSource = ConsentSource.HOST_API) {
        val at = clock.now()
        consent = granted
        allowReports()
        enqueue {
            val before = auth.consent
            auth.setConsent(granted)
            // Whose decision it is gets fixed here: the record goes out later, maybe after a visitor change.
            val visitor = auth.visitorId
            val decision = if (granted) "GRANTED" else if (before) "REVOKED" else "DENIED"
            withContext(Dispatchers.Main.immediate) { recordConsent(decision, source, visitor, at) }
        }
        choicesChanged()
        if (visibleChats > 0) triggers.load()
        log.info("setConsent: $granted")
    }

    /**
     * Outside the command queue: on a hung network neither sending nor `logout` waits for the record. Each record waits
     * for the previous one, so the server gets the decisions in order.
     */
    private fun recordConsent(decision: String, source: ConsentSource, visitor: String?, at: Long) {
        val previous = consentRecord
        consentRecord = main.launch {
            previous?.join()
            if (config == null) {
                loadConfig()
                configRequest?.join()
            }
            // A record in the evidence log only if the organization has the consent banner enabled.
            val consent = config?.consent?.takeIf { it.enabled } ?: return@launch
            api.recordConsent(appId, visitor, decision, source, consent, at)
        }
    }

    // endregion
    // region From below

    private fun enqueue(command: suspend () -> Unit) {
        commands.trySend(command)
    }

    private fun statusChanged(new: Status) {
        status = new
        if (new == Status.Open) isSignInRequired = false
        if (new is Status.Refused) isSignInRequired = new.reason == AuthRefusal.Reason.SIGN_IN_REQUIRED
        // Settings that did not arrive without network are requested again along with the connection.
        if (new == Status.Open && config == null) loadConfig()
        when {
            new !is Status.Refused -> log.info("connection: $new")
            new.reason == AuthRefusal.Reason.UNAVAILABLE -> log.failure("sign-in refused: ${new.reason}")
            else -> log.error("sign-in refused: ${new.reason}")
        }
        notify(Event.CHANGED)
    }

    /** Runs on [serial]: reads the engine there and takes only the results to the main thread. */
    private suspend fun engineChanged(change: SyncEngine.Change) {
        val total = engine.totalUnread
        val hasConversations = engine.previews.isNotEmpty()
        val failures = engine.outbox.mapNotNull { draft -> (draft.state as? OutgoingMessage.State.Failed)?.let { draft.id to it.why } }.toMap()
        withContext(Dispatchers.Main.immediate) {
            // Another person's token without `identify`: the same steps, except for the socket, which is the new
            // person's already. In the middle of a switch those steps are under way.
            if (change == SyncEngine.Change.Visitor && forgetting == 0) {
                forgetVisitorInput()
                triggers.visitorChanged()
                forgetNotifications()
            }
            if (forgetting == 0) setUnread(total)
            if (forgetting == 0 && hasConversations && !hadConversation) {
                hadConversation = true
                storeChoices()
            }
            // The refusal reason goes to the log: the app learns it without a screen. The message text does not.
            for ((id, why) in failures) if (id !in reportedFailures) {
                val line = "message not sent: ${why.logged}"
                if (why.isExpected) log.error(line) else log.failure(line)
            }
            reportedFailures = failures.keys
            if (change is SyncEngine.Change.Ephemeral) {
                if (forgetting == 0) ephemeral.forEach { it(change.event) }
            } else {
                notify(Event.CHANGED)
            }
        }
    }

    private fun setUnread(count: Int) {
        if (unread == count) return
        unread = count
        onUnread(count)
    }

    // endregion
    // region Config

    private var configRequest: Job? = null
    private var configLoadedAt: Long? = null

    /** Loaded a moment ago: `present` waits for the config and the screen appears right after, one request is enough. */
    private val configIsFresh: Boolean get() = configLoadedAt.let { it != null && clock.elapsed() - it < 5_000 }

    /**
     * The server refused this client the chat: the reason from the config response. Holds until a new request returns
     * settings. [config] stays: a chat that is already open is not closed and keeps its look.
     */
    var clientRefusal: String? = null
        private set

    private fun loadConfig() {
        if (configRequest?.isActive == true) return
        configRequest = main.launch {
            do {
                val connected = status == Status.Open
                try {
                    config = api.config(appId)
                    clientRefusal = null
                    configLoadedAt = clock.elapsed()
                    allowReports()
                } catch (refused: ApiException.Unsupported) {
                    clientRefusal = refused.reason
                    log.error("chat is disabled for this client by the server, reason: ${refused.reason.loggedCode}")
                } catch (error: ApiException) {
                    log.error("organization config not loaded: ${error.logged}")
                }
                notify(Event.CHANGED)
                // Hung without network and failed after the connection had returned: nobody else would ask again.
            } while (config == null && clientRefusal == null && !connected && status == Status.Open)
        }
    }

    /**
     * Whether the chat can be opened. Only the config response knows of a refusal: the first presentation in a launch
     * waits for it, but no longer than [patience]: with no network or a slow one the chat opens. The request itself goes
     * on after the time is up. After a refusal every presentation asks again.
     */
    suspend fun chatAllowed(patience: Long = 2_000): Boolean {
        if (config == null || clientRefusal != null) {
            loadConfig()
            withTimeoutOrNull(patience) { configRequest?.join() }
        }
        return clientRefusal == null
    }

    // endregion

    // The last one: the work starts on another thread at once and needs every field above.
    init {
        val context = appContext
        background.launch {
            // A failed step does not stop the next one, so each is a task of its own and not a child of this one.
            suspend fun step(work: suspend () -> Unit) = background.launch { work() }.join()
            step(ready)
            engine.appContext = context
            step(auth::load)
            step(device::load)
            isDeviceKnown.complete(Unit)
            device.tellServer()
            step { eraseFiles(true) }
            step(::loadChoices)
            for (command in commands) step(command)
        }
        background.launch {
            for (event in supervisor.events) when (event) {
                is ConnectionSupervisor.Event.Opened -> {
                    engine.attach(event.connection)
                    background.launch { device.register(event.connection) }
                }
                is ConnectionSupervisor.Event.StatusChanged -> withContext(Dispatchers.Main.immediate) { statusChanged(event.status) }
            }
        }
        background.launch { for (change in engine.changes) engineChanged(change) }
        background.launch { device.work() }
        log.info("configure: $appId, ${ai.trusend.sdk.api.SDK_VERSION}")
    }

    companion object {
        const val GATEWAY = "wss://gateway.trusend.ai/rsocket"
        const val LEAVE_DELAY = 700L
        const val CART_INTERVAL = 15_000L
        const val SOUND = "sound"
        const val IN_CHAT = "in-chat"
        const val RETURN_WINDOW = 30 * 60_000L
        const val TRANSLATION = "translation"
        const val VERDICTS = "verdicts"
        const val TRIGGERS = "triggers"
        const val HAD_CONVERSATION = "had-conversation"
        const val RECONCILE_INTERVAL = 5 * 60_000L
        const val RECONCILE_LIMIT = 10_000L

        /** How long a notification waits for the storage. Firebase gives it 20 seconds in all. */
        const val PUSH_PATIENCE = 5_000L
    }
}
