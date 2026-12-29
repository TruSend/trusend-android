package ai.trusend.sdk.sync

import ai.trusend.sdk.loggedCode
import ai.trusend.sdk.rsocket.RSocketException
import ai.trusend.sdk.text
import ai.trusend.sdk.whole
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The app's Shopify cart tied to a conversation: which cart the server holds, what to ask it and what its answer means.
 * It sends nothing itself, [CartSync] does.
 *
 * The cart identifier is a secret: whoever holds it can read the cart. It lives here, in memory, and goes only into
 * request bodies: not to the log, not to disk, not into a URL. So nothing that carries it is a data class, whose text
 * would name it.
 */
internal class CartBinding {
    /** The visitor's own message the binding hangs on. */
    data class Anchor(val chatId: Long, val messageId: Long)

    /** What a message says about the cart. [cart] is `null`: there is none any more. */
    class Pointer(val cart: String?) {
        fun encoded(): JSONObject = JSONObject().put("cartId", cart ?: JSONObject.NULL)
    }

    /** @property cart the cart the answer will be about. */
    class Ask(val route: String, val body: JSONObject, val cart: String?)

    /** The answer of `chat.cart.set` and `chat.cart.refresh`, and `shopifyCart` in the answer of `chat.send`. */
    class Answer private constructor(val status: String, val bindingId: String?, val revision: Long?) {
        val isBound: Boolean get() = status == "PENDING" || status == "CLEARED"

        companion object {
            fun from(json: JSONObject?): Answer? = json?.text("status")?.let { Answer(it, json.text("bindingId"), json.whole("bindingRevision")) }
        }
    }

    /** What the app has named. `null`: there is no cart. */
    var cart: String? = null
    var anchor: Anchor? = null
        private set

    /** The cart the server holds for this conversation. */
    private var bound: String? = null
    private var bindingId: String? = null
    private var revision = 0L

    /** The server has the feature off: it is not asked until the next launch. */
    private var isDisabled = false

    /**
     * A cart the server did not take, and how many times in a row. It refuses a cart of another conversation every time,
     * so the reconciliation keeps quiet about it.
     */
    private var refused: String? = null
    private var refusals = 0

    /** For `chat.send`; `null`: nothing to say. An absent cart is named only while the server still holds one. */
    val pointer: Pointer? get() = if (isDisabled || cart == null && bound == null) null else Pointer(cart)

    /** What to ask now; nothing before the first message. */
    val ask: Ask?
        get() {
            val anchor = anchor
            if (isDisabled || anchor == null) return null
            if (cart != bound) {
                // The second attempt goes with the version from the refusal. A second refusal: the cart is taken.
                if (refusals >= 2 && refused == cart) return null
                val body = Pointer(cart).encoded().put("chatId", anchor.chatId).put("anchorMessageId", anchor.messageId).put("expectedBindingRevision", revision)
                return Ask(SET, body, cart)
            }
            if (bound == null || bindingId == null) return null
            return Ask("chat.cart.refresh", JSONObject().put("bindingId", bindingId).put("bindingRevision", revision), bound)
        }

    /**
     * The visitor's message is on the server: the binding hangs on it from now on.
     *
     * @param pointer what the message carried.
     */
    // ponytail: a message repeated after a lost answer brings the first answer; if the cart was replaced in between, the
    // server holds the older one until the next message.
    fun sent(chatId: Long, messageId: Long, pointer: Pointer?, answer: Answer?) {
        if (anchor?.chatId != chatId) forget()
        anchor = Anchor(chatId, messageId)
        if (pointer != null && answer != null) adopt(answer, pointer.cart)
    }

    /** @param asked the cart the answer is about. */
    fun adopt(answer: Answer, asked: String?) {
        when (answer.status) {
            "DISABLED" -> isDisabled = true
            // The discussion of the anchor is closed: the next message begins a new binding.
            "INVALID" -> forget()
            else -> {
                // Whatever is not a consent is a refusal, a status this version does not know included.
                if (answer.isBound) {
                    bound = asked
                    refusals = 0
                } else {
                    refusals = if (refused == asked) refusals + 1 else 1
                    refused = asked
                }
                bindingId = answer.bindingId ?: bindingId
                revision = answer.revision ?: revision
            }
        }
    }

    /** The app's cart stays: it belongs to the app, not to the visitor. */
    fun forget() {
        anchor = null
        bound = null
        bindingId = null
        revision = 0
        refused = null
        refusals = 0
    }

    /** The body of a report about [add]; `null` if its conversation has no binding: the server would not take it. */
    fun report(add: CartAdd): JSONObject? {
        if (isDisabled || bindingId == null || anchor?.chatId != add.chatId) return null
        return JSONObject().put("chatId", add.chatId).put("eventId", add.eventId).put("sourceMessageId", add.sourceMessageId).put("productRef", add.productRef)
            .put("variantRef", add.variantId).put("addQuantity", 1).put("bindingId", bindingId).put("bindingRevision", revision)
    }

    companion object {
        const val SET = "chat.cart.set"
    }
}

/**
 * A product the app has added from a card.
 *
 * @property sourceMessageId the message with the card.
 */
internal class CartAdd(val chatId: Long, val sourceMessageId: Long, val productRef: String, val variantId: String) {
    /** One per tap: a repeated report carries the same one. */
    val eventId: String = UUID.randomUUID().toString()
}

/**
 * Keeps the server's cart the same as the app's. The visitor sees none of it: a failure is a line in the log, and no
 * message waits for it.
 *
 * Runs where the engine does, on the dispatcher of [scope].
 */
internal class CartSync(private val scope: CoroutineScope, private val log: (String) -> Unit, private val request: suspend (String, JSONObject) -> JSONObject) {
    val binding = CartBinding()

    /** Added during a run: their reports need the binding it ends with. */
    private val added = ArrayList<CartAdd>()

    /** Reports the server has not answered. */
    private val reports = ArrayDeque<JSONObject>()
    private var run: Job? = null
    private var isDue = false

    /**
     * Names the app's cart to the server, or asks it to read the same one again. One request at a time: of two
     * `chat.cart.set` against one version the second is a conflict. Whoever asks during a run gets one more after it.
     */
    fun sync() {
        isDue = true
        if (run != null) return
        run = scope.launch {
            try {
                while (isDue) {
                    isDue = false
                    reconcile()
                    // Not before a run that is due: it may bind a new cart.
                    if (!isDue && added.isNotEmpty()) {
                        queueReports()
                        isDue = true
                    }
                }
            } finally {
                run = null
            }
        }
    }

    /**
     * The app's handler has added a product. The report is the first step of a reconciliation. If one is running, the
     * report waits for it: the app may have named a new cart in the handler, and its binding is on its way.
     */
    fun add(item: CartAdd) {
        added += item
        if (run != null) return
        queueReports()
        sync()
    }

    /** What belongs to the previous visitor. */
    fun forget() {
        binding.forget()
        added.clear()
        reports.clear()
    }

    private fun queueReports() {
        added.mapNotNullTo(reports, binding::report)
        added.clear()
    }

    private suspend fun reconcile() {
        sendReports()
        while (true) {
            val ask = binding.ask ?: return
            val anchor = binding.anchor
            val answer = try {
                CartBinding.Answer.from(request(ask.route, ask.body))
            } catch (_: SyncException) {
                null
            } catch (_: RSocketException) {
                null
            } ?: return log("cart: ${ask.route} failed")
            // The answer is about the anchor it was asked under. A message sent meanwhile has a binding of its own, and a
            // late `INVALID` would erase it.
            if (binding.anchor != anchor) return
            binding.adopt(answer, ask.cart)
            if (!answer.isBound) log("cart: ${ask.route}, ${answer.status.loggedCode}")
            // Once more with the version from the answer; `ask` ends it after a second refusal.
            if (ask.route != CartBinding.SET || answer.status != "CONFLICT") return
        }
    }

    // ponytail: a report lost with the connection waits for the next reconciliation, with a closed chat for the next opening.
    // It needs a timer of its own if agents miss additions in the feed.
    private suspend fun sendReports() {
        while (true) {
            val report = reports.firstOrNull() ?: return
            try {
                request("chat.cart.interaction.report", report)
            } catch (error: SyncException) {
                if (error == SyncException.Offline) return log("cart: report not delivered")
                log("cart: report refused, ${(error as? SyncException.Refused)?.code.loggedCode}")
            } catch (error: RSocketException) {
                if (error !is RSocketException.Remote || error.error.gateway?.retryable == true) return log("cart: report not delivered")
                log("cart: report refused, ${error.error.gateway?.code.loggedCode}")
            }
            // The visitor may have changed meanwhile.
            if (reports.firstOrNull() === report) reports.removeFirst()
        }
    }
}
