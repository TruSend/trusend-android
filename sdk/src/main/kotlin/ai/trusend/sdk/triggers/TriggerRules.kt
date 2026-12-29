package ai.trusend.sdk.triggers

import ai.trusend.sdk.chat.Field
import ai.trusend.sdk.chat.asDate
import ai.trusend.sdk.chat.shown
import ai.trusend.sdk.items
import ai.trusend.sdk.parseObject
import ai.trusend.sdk.text
import ai.trusend.sdk.whole
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.regex.PatternSyntaxException
import org.json.JSONArray
import org.json.JSONObject

// The response of `GET /public/sdk/triggers` and the choice of a trigger, without a screen or a network.

/** A trigger that cannot be read is dropped as a whole: a condition skipped out of ignorance would widen the audience. */
internal data class Trigger(
    val id: Long,
    /** `FIRST_VISIT`, `TIME_ON_SITE` and others. */
    val type: String,
    val action: Action,
    val seconds: Int? = null,
    /** Of `BUSINESS_HOURS`: `INSIDE`, `OUTSIDE`. */
    val mode: String? = null,
    val conditions: List<Condition> = emptyList(),
    val delivery: Delivery = Delivery(),
) {
    /** [value] is as the agent typed it. */
    data class Condition(val field: String, val operator: String, val value: String)

    data class Delivery(
        /** Seconds between the match and the display. */
        val delay: Int = 0,
        val frequency: String = "ONCE_PER_SESSION",
        /** N of `ONCE_PER_N_DAYS`. */
        val frequencyDays: Int = 7,
        val priority: Int? = null,
        /** A date, `2026-10-31`, or an ISO 8601 moment. */
        val from: String? = null,
        val to: String? = null,
    )

    sealed interface Action {
        /** The message the chat opens with. */
        data class Message(val text: String, val carriesContext: Boolean = false) : Action

        /** A form. */
        data class Collect(val fields: List<Field>) : Action

        /** `ASSIGN_TAG`, `ASSIGN_TEAM`, `SET_PRIORITY`: the server applies them on the visitor's first reply. */
        data object Discussion : Action

        /** Bubbles, banners, flows: the SDK draws nothing over the app. */
        data class Other(val kind: String) : Action
    }

    companion object {
        fun from(json: JSONObject): Trigger? {
            val params = json.optJSONObject("params") ?: JSONObject()
            val delivery = json.optJSONObject("delivery") ?: JSONObject()
            val range = delivery.optJSONObject("dateRange")
            return Trigger(
                id = json.whole("id")?.takeIf { it > 0 } ?: return null,
                type = (json.code("type") ?: params.code("type")) ?: return null,
                action = action(json.optJSONObject("action") ?: return null) ?: return null,
                seconds = params.opt("seconds") as? Int,
                mode = params.code("mode"),
                conditions = json.optJSONArray("conditions").items().map { condition(it as? JSONObject) ?: return null },
                delivery = Delivery(
                    (delivery.opt("delay") as? Int ?: 0).coerceAtLeast(0), delivery.code("frequency") ?: "ONCE_PER_SESSION",
                    delivery.opt("frequencyDays") as? Int ?: 7, delivery.opt("priority") as? Int, range?.text("from"), range?.text("to"),
                ),
            )
        }

        private fun condition(json: JSONObject?): Condition? {
            return Condition(json?.code("field") ?: return null, json.code("operator") ?: return null, json.text("value") ?: return null)
        }

        private fun action(json: JSONObject): Action? = when (val kind = json.code("type")) {
            null -> null
            "SEND_MESSAGE" -> json.shown("messageText")?.let { Action.Message(it, carriesContext = json.opt("carryContext") == true) }
            "COLLECT_DATA" -> json.optJSONArray("collectFields").items().map { field(it as? JSONObject) ?: return null }.takeIf { it.isNotEmpty() }?.let(Action::Collect)
            "ASSIGN_TAG", "ASSIGN_TEAM", "SET_PRIORITY" -> Action.Discussion
            else -> Action.Other(kind)
        }

        /** Only these types arrive with everything a field needs: a list, for one, comes without its options. */
        private fun field(json: JSONObject?): Field? {
            val type = json?.code("type").takeIf { it == "EMAIL" || it == "PHONE" } ?: "TEXT"
            return Field(json?.shown("fieldId") ?: return null, json.shown("label") ?: return null, type, required = json.opt("required") == true)
        }

        /** A value of an enum; the case is forgiven. */
        private fun JSONObject.code(key: String): String? = text(key)?.uppercase(Locale.ROOT)
    }
}

/** The response as a whole: limits for all triggers have the server's defaults. */
internal class Triggers(
    val list: List<Trigger> = emptyList(),
    /** How many messages and forms the visitor sees per launch. */
    val sessionCap: Int = 2,
    /** Seconds between any two of them. */
    val minInterval: Int = 30,
    val suppressIfActiveChat: Boolean = true,
    /** Triggers that could not be read: for the log. */
    val dropped: Int = 0,
) {
    companion object {
        fun from(json: JSONObject): Triggers {
            val raw = json.optJSONArray("triggers").items()
            val list = raw.mapNotNull { (it as? JSONObject)?.let(Trigger::from) }
            val rules = json.optJSONObject("globalRules") ?: JSONObject()
            return Triggers(
                list, rules.opt("sessionCap") as? Int ?: 2, rules.opt("minIntervalBetweenTriggers") as? Int ?: 30,
                rules.opt("suppressIfActiveChat") as? Boolean ?: true, raw.size - list.size,
            )
        }
    }
}

/** What has been shown. [visitor] goes to disk with consent, the rest lives until the end of the launch. */
internal class TriggerLedger(var visitor: Visitor = Visitor(), var nudges: Int = 0, var lastNudgeAt: Long? = null) {
    data class Visitor(
        /** Launches of the app with the SDK: a "visit" of triggers. */
        val launches: Int = 1,
        /** The visitor has written to the chat. */
        val chatted: Boolean = false,
        /** When a trigger that does not come back every launch was shown, wall clock, ms. */
        val fired: Map<Long, Long> = emptyMap(),
    ) {
        val stored: String
            get() = JSONObject().put("launches", launches).put("chatted", chatted)
                .put("fired", JSONObject().apply { for ((id, at) in fired) put("$id", at) }).toString()

        companion object {
            fun from(stored: String?): Visitor? {
                val json = stored?.let(::parseObject) ?: return null
                val fired = json.optJSONObject("fired") ?: JSONObject()
                return Visitor(
                    json.opt("launches") as? Int ?: return null, json.opt("chatted") == true,
                    fired.keys().asSequence().mapNotNull { key -> key.toLongOrNull()?.let { id -> fired.whole(key)?.let { id to it } } }.toMap(),
                )
            }
        }
    }

    private val firedThisLaunch = HashSet<Long>()

    fun mayFire(trigger: Trigger, now: Long): Boolean {
        val last = visitor.fired[trigger.id]
        return when (trigger.delivery.frequency) {
            "ONCE_PER_SESSION" -> trigger.id !in firedThisLaunch
            "ONCE_EVER" -> last == null
            "ONCE_PER_N_DAYS" -> last == null || now - last >= trigger.delivery.frequencyDays * 86_400_000L
            "UNLIMITED" -> true
            else -> false
        }
    }

    fun record(trigger: Trigger, now: Long) {
        firedThisLaunch += trigger.id
        if (trigger.delivery.frequency == "ONCE_EVER" || trigger.delivery.frequency == "ONCE_PER_N_DAYS") {
            visitor = visitor.copy(fired = visitor.fired + (trigger.id to now))
        }
        if (trigger.action is Trigger.Action.Message || trigger.action is Trigger.Action.Collect) {
            nudges += 1
            lastNudgeAt = now
        }
    }
}

/** @property type `MOBILE` or `TABLET`. */
internal data class Device(
    val type: String = "MOBILE",
    /** A BCP 47 tag. */
    val language: String = "en",
    /** ISO 3166. */
    val region: String? = null,
)

/** Picks a trigger at the moment the visitor opens the chat: an app has no other place for it. */
internal object TriggerRules {
    /** What is known about the visitor and the moment. */
    data class Signals(
        /** Wall clock, ms. */
        val now: Long,
        /** How long the app has been on screen in this launch, ms. */
        val timeInApp: Long = 0,
        /** `null`: the organization's settings have not arrived yet. */
        val teamIsAvailable: Boolean? = null,
        val isIdentified: Boolean = false,
        val device: Device = Device(),
        /** No messages: a trigger's message has a place to stand. */
        val chatIsEmpty: Boolean = true,
        /** The visitor is already talking to the team. */
        val chatIsActive: Boolean = false,
        val zone: TimeZone = TimeZone.getDefault(),
    )

    /**
     * @property nudge the message or the form for the screen.
     * @property actions matched at the same moment: they go with the reply to the message.
     */
    class Choice(val nudge: Trigger, val actions: List<Trigger> = emptyList())

    /**
     * The rest are signals of a web page, events the SDK does not have (`CUSTOM_EVENT`), and `IDLE_TIMEOUT`: whoever
     * opens the chat is not idle.
     */
    private val types = setOf("FIRST_VISIT", "RETURNING_VISIT", "TIME_ON_SITE", "BUSINESS_HOURS")
    private val conditions = setOf("DEVICE_TYPE", "HAS_CHATTED_BEFORE", "OS", "COUNTRY", "BROWSER_LANGUAGE", "VISIT_COUNT", "IS_AUTHENTICATED", "DAY_OF_WEEK")

    /** The server applies no more. */
    private const val MAX_ACTIONS = 50

    /** Why the trigger never fires in an app, for the integrator's log. */
    fun inapplicable(trigger: Trigger): String? {
        val foreign = trigger.conditions.firstOrNull { it.field !in conditions }
        return when {
            trigger.type !in types -> "type ${trigger.type}"
            foreign != null -> "condition ${foreign.field}"
            trigger.action is Trigger.Action.Other -> "action ${trigger.action.kind}"
            else -> null
        }
    }

    fun pick(triggers: Triggers, ledger: TriggerLedger, signals: Signals): Choice? {
        if (triggers.suppressIfActiveChat && signals.chatIsActive) return null
        if (ledger.nudges >= triggers.sessionCap) return null
        if (ledger.lastNudgeAt?.let { signals.now - it < triggers.minInterval * 1_000L } == true) return null
        // The order of the server.
        val ready = triggers.list.filter { inapplicable(it) == null && ledger.mayFire(it, signals.now) && matches(it, ledger, signals) }
            .sortedWith(compareBy({ it.delivery.priority ?: 100 }, { it.id }))
        val nudge = ready.firstOrNull { it.action is Trigger.Action.Collect || (it.action is Trigger.Action.Message && signals.chatIsEmpty) } ?: return null
        // The server takes actions only with a message that carries its context.
        val carries = (nudge.action as? Trigger.Action.Message)?.carriesContext == true
        return Choice(nudge, if (carries) ready.filter { it.action == Trigger.Action.Discussion }.take(MAX_ACTIONS) else emptyList())
    }

    private fun matches(trigger: Trigger, ledger: TriggerLedger, signals: Signals): Boolean {
        val isTime = when (trigger.type) {
            "FIRST_VISIT" -> ledger.visitor.launches == 1
            "RETURNING_VISIT" -> ledger.visitor.launches > 1
            "TIME_ON_SITE" -> trigger.seconds != null
            "BUSINESS_HOURS" -> trigger.mode == when (signals.teamIsAvailable) {
                true -> "INSIDE"
                false -> "OUTSIDE"
                null -> return false
            }
            else -> false
        }
        // The delay counts from the match, and triggers are looked at once, when the chat opens: it adds to the time.
        val wait = trigger.delivery.delay + (trigger.seconds.takeIf { trigger.type == "TIME_ON_SITE" } ?: 0).toLong()
        return isTime && signals.timeInApp >= wait * 1_000 && isInRange(trigger.delivery, signals) && trigger.conditions.all { holds(it, ledger, signals) }
    }

    /** A bound that cannot be read is open: the server checks it when it is saved. */
    private fun isInRange(delivery: Trigger.Delivery, signals: Signals): Boolean {
        val from = bound(delivery.from, 0, signals.zone)
        val to = bound(delivery.to, 1, signals.zone)
        return (from == null || signals.now >= from) && (to == null || signals.now < to)
    }

    /** A date without a time is the visitor's calendar day, the last one included. */
    private fun bound(value: String?, daysAfter: Int, zone: TimeZone): Long? {
        val (year, month, day) = Regex("""(\d{4})-(\d\d)-(\d\d)""").matchEntire(value ?: return null)?.destructured ?: return value.asDate()
        return GregorianCalendar(zone, Locale.ROOT).run {
            clear()
            set(year.toInt(), month.toInt() - 1, day.toInt() + daysAfter)
            timeInMillis
        }
    }

    /** The agent types the value by hand: the case does not matter, "yes", `true` and `1` are the same. */
    private fun holds(condition: Trigger.Condition, ledger: TriggerLedger, signals: Signals): Boolean {
        val typed = condition.value
        val (actual, expected) = when (condition.field) {
            "DEVICE_TYPE" -> signals.device.type to typed
            "OS" -> "Android" to typed
            "COUNTRY" -> signals.device.region.orEmpty() to typed
            "VISIT_COUNT" -> "${ledger.visitor.launches}" to typed
            "HAS_CHATTED_BEFORE" -> "${ledger.visitor.chatted || !signals.chatIsEmpty}" to boolean(typed)
            "IS_AUTHENTICATED" -> "${signals.isIdentified}" to boolean(typed)
            // "ru" is any Russian, "ru-RU" is that one only.
            "BROWSER_LANGUAGE" -> (if ('-' in typed) signals.device.language else signals.device.language.substringBefore('-')) to typed
            "DAY_OF_WEEK" -> {
                val today = GregorianCalendar(signals.zone, Locale.ROOT).apply { timeInMillis = signals.now }.get(Calendar.DAY_OF_WEEK)
                weekdays[today - 1][0] to weekday(typed)
            }
            else -> return false
        }
        return compare(actual, condition.operator, expected)
    }

    private fun compare(actual: String, operator: String, expected: String): Boolean {
        val (a, e) = plain(actual) to plain(expected)
        return when (operator) {
            "EQUALS", "IS" -> a == e
            "NOT_EQUALS", "IS_NOT" -> a != e
            "CONTAINS" -> e in a
            "NOT_CONTAINS" -> e !in a
            "STARTS_WITH" -> a.startsWith(e)
            "GT", "LT" -> {
                val (left, right) = (a.toDoubleOrNull() ?: return false) to (e.toDoubleOrNull() ?: return false)
                if (operator == "GT") left > right else left < right
            }
            // The server checks patterns too: a long one is not run here either.
            "MATCHES_REGEX" -> expected.length <= 200 && try {
                Regex(expected).containsMatchIn(actual.take(256))
            } catch (_: PatternSyntaxException) {
                false
            }
            else -> false
        }
    }

    private fun plain(value: String) = value.trim().lowercase(Locale.ROOT)

    private fun boolean(value: String): String = when (plain(value)) {
        "true", "yes", "1", "да", "y" -> "true"
        "false", "no", "0", "нет", "n" -> "false"
        else -> value
    }

    /** From Sunday, as the calendar counts. The first word is what is compared. */
    private val weekdays = listOf(
        listOf("sunday", "sun", "воскресенье", "вс", "7"), listOf("monday", "mon", "понедельник", "пн", "1"),
        listOf("tuesday", "tue", "вторник", "вт", "2"), listOf("wednesday", "wed", "среда", "ср", "3"),
        listOf("thursday", "thu", "четверг", "чт", "4"), listOf("friday", "fri", "пятница", "пт", "5"),
        listOf("saturday", "sat", "суббота", "сб", "6"),
    )

    private fun weekday(value: String): String = weekdays.firstOrNull { plain(value) in it }?.get(0) ?: value
}

/**
 * What the first reply says about the message it answers: root fields of `chat.send` and `media.group.send`. Taken once,
 * the same on every retry.
 */
internal data class ProactiveSend(val triggerId: Long, val actionIds: List<Long>, val appId: String, val sessionId: String) {
    val fields: Array<Pair<String, Any?>>
        get() = arrayOf(
            "proactiveTriggerId" to triggerId,
            "proactiveActionTriggerIds" to actionIds.takeIf { it.isNotEmpty() }?.let(::JSONArray),
            "proactiveContext" to JSONObject().put("appId", appId).put("sessionId", sessionId),
        )
}
