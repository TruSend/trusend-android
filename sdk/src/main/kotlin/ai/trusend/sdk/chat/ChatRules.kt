package ai.trusend.sdk.chat

import ai.trusend.sdk.L10n
import ai.trusend.sdk.auth.AuthRefusal
import ai.trusend.sdk.cut
import ai.trusend.sdk.objects
import ai.trusend.sdk.rsocket.ConnectionSupervisor.Status
import ai.trusend.sdk.text
import java.util.Locale
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

// Chat screen numbers and rules. Nothing here touches Android.

/** The button of a product tile. */
internal enum class ProductButton {
    /** "Add to cart": the app has a handler, the tile has a variant, the product is not sold out. */
    ADD,

    /** The handler is running: another tap does nothing. */
    BUSY,

    /** "In cart", until the chat is closed. What is really in the cart, the SDK does not know. */
    IN_CART,

    /** The page of the product is all there is to offer. */
    OPEN, NONE;

    companion object {
        fun of(product: ActionCard.Product, hasHandler: Boolean, isBusy: Boolean = false, isAdded: Boolean = false): ProductButton = when {
            !hasHandler || product.variantId == null || product.available == false -> if (product.url != null) OPEN else NONE
            isAdded -> IN_CART
            isBusy -> BUSY
            else -> ADD
        }
    }
}

/** What the server accepts as an attachment: a copy of its media settings. */
internal object UploadRules {
    const val MAX_COUNT = 10
    const val MAX_SIZE = 50L shl 20

    /** Executables and scripts: their own refusal line, clearer than "type not supported". */
    private val blocked = setOf("exe", "bat", "cmd", "com", "scr", "msi", "sh", "js", "jar", "apk", "app", "dmg", "vbs", "ps1", "dll", "ipa")

    /**
     * The type is taken from the extension, not from the system: the server checks both the extension and the declared
     * type, and the system names some types differently. HEIC is not listed: a photo is sent as JPEG. The server accepts
     * `.svg`, but it is executable markup, so it is intentionally absent here.
     */
    val types = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp", "bmp" to "image/bmp",
        "mp4" to "video/mp4", "mov" to "video/quicktime", "avi" to "video/x-msvideo", "mkv" to "video/x-matroska", "wmv" to "video/x-ms-wmv",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "ogg" to "audio/ogg", "m4a" to "audio/mp4",
        "pdf" to "application/pdf", "doc" to "application/msword", "txt" to "text/plain", "rtf" to "text/rtf", "csv" to "text/csv",
        "xls" to "application/vnd.ms-excel",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "zip" to "application/zip", "rar" to "application/x-rar-compressed", "7z" to "application/x-7z-compressed",
        "tar" to "application/x-tar", "gz" to "application/gzip",
    )

    /**
     * What a tap opens in the viewer or in another app: the types above and what an agent may send besides. Markup that
     * runs (HTML, SVG, a web archive) is not here: it is offered to share.
     */
    val openable = types.keys + setOf("heic", "heif", "tif", "tiff", "m4v", "aac", "ppt", "pptx")

    /** Refusal string key, or `null` if the file is fine: the server would answer the same, but after the upload. */
    fun problem(extension: String, size: Long, alreadyChosen: Int): String? = when {
        alreadyChosen >= MAX_COUNT -> "attachment.error.tooMany"
        extension in blocked -> "attachment.error.blockedType"
        size > MAX_SIZE -> "attachment.error.tooLarge"
        extension !in types -> "attachment.error.unsupportedType"
        else -> null
    }
}

internal fun String.fileExtension(): String = substringAfterLast('.', "").lowercase(Locale.ROOT)

/** When an incoming message counts as read. */
internal object ReadRule {
    /** How long a message must stay on screen, ms. */
    const val DWELL = 600L

    /** At least half visible; a message taller than the feed window: when it fills half the window. */
    fun isSeen(top: Int, bottom: Int, viewportTop: Int, viewportBottom: Int): Boolean {
        val (height, viewport) = bottom - top to viewportBottom - viewportTop
        if (height <= 0 || viewport <= 0) return false
        return (minOf(bottom, viewportBottom) - maxOf(top, viewportTop)) * 2 >= minOf(height, viewport)
    }
}

/** Dwell countdown for each incoming message on screen: read is what stayed for [ReadRule.DWELL] without leaving. */
internal class ReadDwell {
    /** @property next in how many ms to check again, `null` if nobody is waiting. */
    class Result(val ripe: Set<Long>, val next: Long?)

    private val since = HashMap<Long, Long>()

    fun update(seen: Set<Long>, now: Long): Result {
        since.keys.retainAll(seen) // left the screen before the time was up: the countdown starts over
        for (id in seen) if (id !in since) since[id] = now
        val ripe = since.filterValues { now - it >= ReadRule.DWELL }.keys.toSet()
        return Result(ripe, since.filterKeys { it !in ripe }.values.minOrNull()?.let { it + ReadRule.DWELL - now })
    }

    fun reset() = since.clear()
}

/**
 * Ratings of AI answers. One per discussion, not per message or screen: they live in the core, leaving the chat does not
 * lose them. Written to disk only with consent.
 *
 * @param stored keys of rated discussions, comma-separated.
 */
internal class AnswerVerdicts(stored: String? = null) {
    enum class Mark { ASK, UP, DOWN }

    sealed interface Step {
        /** Outcome for `chat.resolution.signal`. */
        data class Signal(val outcome: String) : Step

        /** First 👎: no signal, "no" goes out as a visitor message and AI answers again. */
        data object TryAgain : Step
    }

    /** Given in this launch: `true` is 👍, `false` is the second 👎. */
    private val given = LinkedHashMap<String, Boolean>()

    /** The discussion's first 👎: which answer it is under. Memory only. */
    private val declined = HashMap<String, Long>()

    /** Discussions rated in past launches: their answers no longer have buttons. */
    private val earlier = stored?.split(',')?.filter { it.isNotEmpty() }.orEmpty()

    /**
     * What to remember.
     * ponytail: last 200 discussions; if that is not enough, store per chat.
     */
    val stored: String? get() = (earlier.filter { it !in given } + given.keys).takeLast(200).joinToString(",").ifEmpty { null }

    /** What is under the answer; `null` means no buttons. */
    fun mark(key: String, answer: Long): Mark? {
        given[key]?.let { return if (it) Mark.UP else Mark.DOWN }
        if (key in earlier) return null
        return if (declined[key] == answer) Mark.DOWN else Mark.ASK
    }

    /** A tap on 👍 or 👎 under an answer. `null` means already rated, nothing to do. */
    fun rate(key: String, answer: Long, helpful: Boolean): Step? {
        if (mark(key, answer) != Mark.ASK) return null
        if (!helpful && key !in declined) {
            declined[key] = answer
            return Step.TryAgain
        }
        given[key] = helpful
        return Step.Signal(if (helpful) "CONFIRMED" else "HANDOFF")
    }

    /** The signal was not sent: the rating can be given again. */
    fun retract(key: String) {
        given -= key
    }

    companion object {
        /** While the discussion is unknown there is one key per chat: even then a rating is not asked answer after answer. */
        fun key(chat: Long, discussion: Long?): String = "$chat:${discussion ?: 0}"
    }
}

/**
 * Translation in chat: the visitor's answer, showing the original and the translation cache. One per core. The offer
 * belongs to the conversation screen, not here: it appears where the team writes in another language.
 *
 * @param stored the remembered answer, `on` or `off`.
 */
internal class TranslationState(stored: String? = null) {
    /** The server refused: no translation until the end of the launch. */
    var available = true

    /** An answer is already given, in this launch or remembered from a past one: the offer is not shown again. */
    var asked = stored == "on" || stored == "off"
        private set
    private var enabled = stored == "on"

    /** The visitor is viewing the original, the whole chat at once. Memory only. */
    var showsOriginal = false
        private set

    /** Translations by message id, until the end of the launch. */
    private val texts = HashMap<Long, String>()

    /** The texts the server answered for, translated or not: a message is not asked about again until edited. */
    private val answered = HashMap<Long, String>()

    val stored: String? get() = if (!asked) null else if (enabled) "on" else "off"
    val isOn: Boolean get() = available && enabled

    /** "Translation" toggle in the chat menu: while this conversation shows an offer or an answer is already given. */
    fun showsSwitch(offered: Boolean): Boolean = available && (asked || offered)

    /** Visitor's answer: offer button, close cross or menu toggle. */
    fun answer(on: Boolean) {
        enabled = on
        asked = true
        if (on) showsOriginal = false // turning it on again brings the translation back to the screen
    }

    fun toggleOriginal() {
        showsOriginal = !showsOriginal
    }

    /**
     * What goes into one request: up to 50 messages and 10 000 characters. A message over the limit by itself is never
     * sent: a refusal would turn translation off for the whole launch.
     */
    fun batch(messages: List<Pair<Long, String>>): Map<Long, String> {
        var size = 0
        return messages.filter { (id, text) -> answered[id] != text && text.length <= BATCH }.takeLast(50)
            .filter { (_, text) -> (size + text.length <= BATCH).also { if (it) size += text.length } }.toMap()
    }

    fun receive(translated: Map<Long, String>, batch: Map<Long, String>) {
        for ((id, text) in batch) {
            answered[id] = text
            translated[id].let { if (it == null) texts -= id else texts[id] = it }
        }
    }

    /** The visitor or the interface language changed. */
    fun forgetTexts() {
        texts.clear()
        answered.clear()
    }

    /** A message's translation, if it is currently shown: in the feed and wherever the message is quoted. */
    fun shown(id: Long): String? = if (isOn && !showsOriginal) texts[id] else null

    fun isTranslated(id: Long): Boolean = isOn && id in texts

    companion object {
        private const val BATCH = 10_000

        /** What to judge the team's language by: the last three incoming messages; too short a text is not judged. */
        fun sample(incoming: List<String>): String? = incoming.takeLast(3).joinToString("\n").takeIf { it.length >= 20 }

        /**
         * Whether the text is in an alphabet the interface language does not use.
         * ponytail: only for systems without a language detector (before Android 10); it does not tell apart languages
         * with a common alphabet.
         */
        fun isForeignScript(sample: String, language: String): Boolean {
            fun script(of: Int): Character.UnicodeScript = when (val script = Character.UnicodeScript.of(of)) {
                // Japanese is written with all three.
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> Character.UnicodeScript.HAN
                else -> script
            }
            val letters = sample.filter(Char::isLetter).map { script(it.code) }
            val main = letters.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: return false
            val own = when (language) {
                "ru", "uk", "bg" -> Character.UnicodeScript.CYRILLIC
                "el" -> Character.UnicodeScript.GREEK
                "ar" -> Character.UnicodeScript.ARABIC
                "hi" -> Character.UnicodeScript.DEVANAGARI
                "ko" -> Character.UnicodeScript.HANGUL
                "ja", "zh-Hans" -> Character.UnicodeScript.HAN
                else -> Character.UnicodeScript.LATIN
            }
            return main.key != own && main.value * 5 > letters.size * 4
        }

        /** @param tag a BCP 47 tag from the language detector. */
        fun isForeignLanguage(tag: String, language: String): Boolean = (L10n.match(tag) ?: tag) != language

        /** Pause before retrying after `429`, ms: `Retry-After` with a random addition up to half of it, at most 60 s. */
        fun retryPause(retryAfter: Long, jitter: Double = Random.nextDouble()): Long {
            val floor = retryAfter.coerceIn(0, 60) * 1000
            return floor + (jitter * minOf(floor / 2, 60_000 - floor)).toLong()
        }
    }
}

/** When long own text collapses under "Show more". Measured by height, in units of the base font size. */
internal object FoldRule {
    /** Collapsed text height and the least worth hiding. */
    private const val HEIGHT = 320f
    private const val SLACK = 64f

    /** @param scale how many times larger the font is than base: thresholds grow with it. */
    fun folds(textHeight: Float, scale: Float): Boolean = textHeight > (HEIGHT + SLACK) * scale

    /** A whole number of lines, so a line is not cut in half. */
    fun height(pitch: Float, scale: Float): Float = maxOf(1, (HEIGHT * scale / pitch).toInt()) * pitch
}

/** An article written in Slate reads as text: top-level paragraphs on new lines. */
internal object Slate {
    /** ponytail: Slate markup (bold, lists, links) is lost; parse nodes once such articles appear in knowledge bases. */
    fun plainText(json: String): String {
        fun text(node: Any?): String = when (node) {
            is JSONArray -> List(node.length(), node::opt).joinToString("", transform = ::text)
            is JSONObject -> node.opt("text") as? String ?: text(node.opt("children"))
            else -> ""
        }
        val root = try {
            JSONTokener(json).nextValue() as? JSONArray
        } catch (_: JSONException) {
            null
        } catch (_: StackOverflowError) {
            null
        } ?: return json
        return List(root.length(), root::opt).joinToString("\n\n", transform = ::text)
    }
}

/**
 * Swipe to reply: an incoming message is pulled from the line start toward its end. Up to the threshold it follows the
 * finger, beyond it barely moves: showing that the gesture will already trigger.
 */
internal object SwipeReplyRule {
    const val THRESHOLD = 56f
    private const val LIMIT = 80f

    /** Message offset for the finger displacement [dx]; positive is toward the line end. */
    fun offset(dx: Float): Float {
        val pull = maxOf(0f, dx)
        return if (pull <= THRESHOLD) pull else minOf(LIMIT, THRESHOLD + (pull - THRESHOLD) / 4)
    }

    fun isArmed(dx: Float): Boolean = dx >= THRESHOLD
}

/** Line under the name in the header and the status dot. */
internal enum class HeaderStatus {
    /** "Replies instantly", without a dot: AI has no "online". */
    AI,

    /** A human is typing; the dot pulses. */
    TYPING, RESOLVED, CLOSED, ONLINE, IN_HOURS, AWAY;

    companion object {
        /**
         * @param operatorStatus status of this conversation's assignee: `ONLINE`, `AWAY`, `OFFLINE`; `null` means no
         *   assignee or unknown. It outranks the organization's availability both ways: a person present in the
         *   conversation is "Online" even when the organization is closed.
         * @param alwaysOnline the organization declared itself available: an inactive agent does not downgrade that.
         */
        fun resolve(
            aiAnswers: Boolean, humanTyping: Boolean, ending: ChatFeed.Ending?, availability: ChatConfig.Availability,
            operatorStatus: String? = null, alwaysOnline: Boolean = false,
        ): HeaderStatus {
            // A finished conversation does not reply "instantly", even when AI answers: the header says it is finished.
            if (aiAnswers && ending == null) return AI
            if (humanTyping) return TYPING
            if (ending != null) return if (ending == ChatFeed.Ending.RESOLVED) RESOLVED else CLOSED
            when (operatorStatus?.uppercase(Locale.ROOT)) {
                "ONLINE" -> return ONLINE
                "AWAY", "OFFLINE" -> if (availability != ChatConfig.Availability.ONLINE || !alwaysOnline) return AWAY
            }
            return when (availability) {
                ChatConfig.Availability.ONLINE -> ONLINE
                ChatConfig.Availability.IN_HOURS -> IN_HOURS
                ChatConfig.Availability.AWAY -> AWAY
            }
        }
    }
}

/**
 * "Thinking" right after the visitor's own message that AI will answer: seconds pass before the first server event, and
 * the feed would be silent all that time. It always has an end: an answer, a stream, a handoff, a send refusal, a lost
 * connection and a time limit.
 */
internal object AwaitedAnswer {
    /** The server should not be silent longer than this, ms. */
    const val LIMIT = 30_000L

    /** @param sentAt when the screen sent the last message; `null` means it did not. */
    fun isShown(sentAt: Long?, now: Long, aiAnswers: Boolean, connected: Boolean, lastIsOwn: Boolean): Boolean =
        sentAt != null && aiAnswers && connected && lastIsOwn && now - sentAt < LIMIT
}

/** What stands in place of the feed while it has no rows. */
internal enum class EmptyFeed {
    /** There are rows. */
    NONE,

    /** Still waiting for history: indicator. */
    LOADING,

    /** There is history, but no connection and nothing to show: "no connection" and "Retry". */
    OFFLINE,

    /** The conversation is empty: greeting. */
    WELCOME,

    /** The server closed chat to this client. */
    UNAVAILABLE;

    /** The middle of the screen speaks about the connection: the bar above stays silent. */
    val speaksOfConnection: Boolean get() = this == OFFLINE || this == UNAVAILABLE

    companion object {
        /**
         * @param expectsHistory the conversation exists on the server or is not chosen yet. A new one has nothing to
         *   wait for: it is empty even without a connection.
         */
        fun state(hasRows: Boolean, isSynced: Boolean, expectsHistory: Boolean, status: Status): EmptyFeed = when {
            hasRows -> NONE
            // Sign-in refusal is final: nothing to wait for. Without sign-in there is no history: conversation is empty.
            status is Status.Refused -> if (status.reason == AuthRefusal.Reason.SIGN_IN_REQUIRED) WELCOME else UNAVAILABLE
            isSynced || !expectsHistory -> WELCOME
            status == Status.Waiting || status == Status.Exhausted -> OFFLINE
            else -> LOADING
        }
    }
}

/**
 * A trigger's proactive message that opens the chat, or its data collection form. The trigger engine chooses it, one per
 * chat opening: a message has [text], a form has [fields].
 */
internal class ProactiveOpener(val triggerId: Long, val text: String? = null, val fields: List<Field> = emptyList()) {
    companion object {
        /** Form answers go as one visitor message: "Label: value" per line, empty ones skipped. */
        fun answer(fields: List<Field>, values: Map<String, String>): String = fields.mapNotNull { field ->
            values[field.name]?.trim()?.takeIf { it.isNotEmpty() }?.let { "${field.label}: $it" }
        }.joinToString("\n")

        /** The same for the visitor's contact, field id to value, within the server's limits. */
        fun answers(fields: List<Field>, values: Map<String, String>): List<Pair<String, String>> = fields.mapNotNull { field ->
            values[field.name]?.trim()?.takeIf { it.isNotEmpty() && field.name.length <= 100 }?.let { field.name to it.cut(500) }
        }.take(10)

        /**
         * What the visitor has to correct, string keys by field name. Any other refusal (the trigger is off, an agent's
         * value has priority) is the same however often the form is sent, so it is not here.
         */
        fun corrections(reply: JSONObject, asked: List<Pair<String, String>>): Map<String, String> = reply.objects("errors").mapNotNull { error ->
            val name = error.text("fieldId")?.takeIf { name -> asked.any { it.first == name } }
            FormRules.correctable(error.text("code"))?.let { name?.to(it) }
        }.toMap()
    }
}

/** Checks of a form before the server sees it, and its refusals that the visitor can do something about. */
internal object FormRules {
    private val email = Regex("""[^\s@]+@[^\s@]+\.[^\s@]{2,}""")

    fun isEmail(text: String): Boolean = text.length <= 254 && email.matches(text)

    /** String keys by field name. */
    fun problems(fields: List<Field>, values: Map<String, String>): Map<String, String> {
        val errors = LinkedHashMap<String, String>()
        for (field in fields) {
            val value = values[field.name]?.trim().orEmpty()
            when {
                value.isEmpty() || (field.type == "CHECKBOX" && value != "true") -> if (field.required) errors[field.name] = "prechat.error.required"
                field.type == "EMAIL" && !isEmail(value) -> errors[field.name] = "prechat.error.email"
                field.type == "PHONE" && value.count(Char::isDigit) < 5 -> errors[field.name] = "prechat.error.phone"
            }
        }
        return errors
    }

    /** `null`: a refusal about the organization's settings, the visitor cannot fix it. */
    fun correctable(code: String?): String? = when (code) {
        "INVALID_EMAIL" -> "prechat.error.email"
        "INVALID_PHONE" -> "prechat.error.phone"
        // No `+`, and the organization's time zone does not tell the country.
        "PHONE_COUNTRY_CODE_REQUIRED" -> "prechat.error.phoneCountry"
        else -> null
    }
}
