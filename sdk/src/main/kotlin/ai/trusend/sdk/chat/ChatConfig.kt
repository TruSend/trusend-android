package ai.trusend.sdk.chat

import ai.trusend.sdk.api.OrgConfig
import ai.trusend.sdk.home.Starter
import ai.trusend.sdk.items
import ai.trusend.sdk.text
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dashboard settings as the chat screen sees them. The organization's translations for the interface language
 * (`localizedContent`) lie on top.
 */
internal class ChatConfig(config: OrgConfig?, language: String) {
    enum class Availability { ONLINE, IN_HOURS, AWAY }

    private class Section(private val base: JSONObject?, language: String) {
        /** Per-field override: a missing field is inherited, `""` and `[]` are real values. */
        private val local: JSONObject? = base?.optJSONObject("localizedContent")?.let { content ->
            val short = language.substringBefore('-')
            listOf(language, language.uppercase(Locale.ROOT), short, short.uppercase(Locale.ROOT)).firstNotNullOfOrNull(content::optJSONObject)
        }

        fun value(key: String): Any? = if (local?.has(key) == true) local.opt(key) else base?.opt(key)

        fun text(key: String): String? = (value(key) as? String)?.takeIf { it.isNotEmpty() }

        fun flag(key: String, default: Boolean): Boolean = value(key) as? Boolean ?: default
    }

    private val root = config?.json
    private val widget = Section(root?.optJSONObject("widget"), language)
    private val general = Section(root?.optJSONObject("general"), language)

    val isLoaded: Boolean get() = root != null

    // Appearance

    val companyName: String? get() = widget.text("companyName")
    val logoUrl: String? get() = widget.text("logoUrl").asWeb()
    val primaryColor: String? get() = widget.text("primaryColor")
    val messageColor: String? get() = widget.text("messageColor")

    /** `LIGHT`, `DARK`; `AUTO`, `SYSTEM` and unknown follow the device theme. */
    val theme: String? get() = widget.text("theme")
    val showAgentAvatars: Boolean get() = widget.flag("showAgentAvatars", true)
    val showAgentNames: Boolean get() = widget.flag("showAgentNames", true)
    val showTypingIndicator: Boolean get() = widget.flag("showTypingIndicator", true)
    val attachmentsEnabled: Boolean get() = widget.flag("attachmentsEnabled", true)
    val removeBranding: Boolean get() = widget.flag("removeBranding", false)

    /** Sound until the visitor chooses. */
    val soundEnabled: Boolean get() = widget.flag("soundEnabled", true)

    /** "Talk to a human" under an AI answer. */
    val showHumanButton: Boolean get() = widget.flag("showHumanButton", false)
    val welcomeMessage: String? get() = widget.text("welcomeMessage")
    val homeSubtitle: String? get() = widget.text("homeSubtitle")

    // Home and the Help Center

    /** The header of Home shows the name only. */
    val minimalHeader: Boolean get() = widget.text("headerStyle").equals("MINIMAL", ignoreCase = true)

    /** There is a Help Center until it is switched off; before the settings have arrived nothing is promised. */
    val helpEnabled: Boolean get() = root?.let { it.optJSONObject("widget")?.optJSONObject("faqConfig")?.opt("enabled") != false } ?: false

    /** The search field and three articles on Home. */
    val showSearch: Boolean get() = helpEnabled && widget.flag("showSearch", true)

    /** AI answers in the search of the Help Center. */
    val aiAnswers: Boolean get() = root?.optJSONObject("aiAnswers")?.opt("enabled") == true

    /** Free text of the dashboard, in whatever language it was written. */
    val offlineMessage: String? get() = general.text("offlineMessage")

    /** None while the quota keeps AI silent: most of them ask it a question. */
    val starters: List<Starter>
        get() {
            if (aiAgent?.text("pausedReason") == "QUOTA") return emptyList()
            return (widget.value("conversationStarters") as? JSONArray).items().filterIsInstance<JSONObject>().take(50).mapNotNull(Starter::from)
        }

    // Availability

    /** No `availability`: the old `online` field. */
    val availability: Availability
        get() = when (root?.optJSONObject("availability")?.text("human") ?: if (root?.opt("online") == true) "ONLINE" else "AWAY") {
            "ONLINE" -> Availability.ONLINE
            "IN_HOURS" -> Availability.IN_HOURS
            else -> Availability.AWAY
        }

    val nextOpenAt: Long? get() = root?.optJSONObject("availability")?.text("nextOpenAt").asDate()

    /** `MINUTES`, `HOURS`, `A_FEW_HOURS`, `A_DAY`, `A_FEW_DAYS`; `null` also when the dashboard hides the reply time. */
    val replyTime: String? get() = general.text("replyTimeValue").takeIf { general.flag("showReplyTime", true) }

    val alwaysOnline: Boolean get() = general.text("availabilityMode").equals("ALWAYS_ONLINE", ignoreCase = true)

    // Forms

    /**
     * The translation comes as a separate list and is joined by `fieldId`: label and options are shown translated, while
     * the original value is sent.
     */
    val preChatFields: List<Field>
        get() {
            if (!general.flag("preChatEnabled", false)) return emptyList()
            fun fields(value: Any?): List<JSONObject> = (value as? JSONArray).items().filterIsInstance<JSONObject>().take(50)
            fun options(field: JSONObject?): List<String> = field?.optJSONArray("options").items().filterIsInstance<String>().take(200)
            val translated = fields(general.value("preChatFields")).associateBy { it.text("fieldId") }
            return fields(root?.optJSONObject("general")?.opt("preChatFields")).mapNotNull { field ->
                val id = field.shown("fieldId") ?: return@mapNotNull null
                val local = translated[id]
                val values = options(field)
                val labels = options(local).takeIf { it.size == values.size } ?: values
                Field(
                    id, local?.text("label") ?: field.text("label") ?: "", (field.text("type") ?: "TEXT").uppercase(Locale.ROOT),
                    field.opt("required") == true, values.zip(labels, Field::Option),
                )
            }
        }

    /** The visitor may ask for a copy of the conversation by email. */
    val offersTranscript: Boolean get() = (general.text("emailTranscriptMode") ?: "OFF") != "OFF"

    class Banner(val text: String?, val policy: String)

    /** Consent banner: without a policy address there is none. */
    val consentBanner: Banner?
        get() {
            val consent = root?.optJSONObject("consent")?.takeIf { it.opt("enabled") == true }
            return consent?.text("privacyPolicyUrl").asWeb()?.let { Banner(consent?.shown("text"), it) }
        }

    // AI

    private val aiAgent: JSONObject? get() = root?.optJSONObject("aiAgent")

    val aiEnabled: Boolean get() = aiAgent?.opt("enabled") == true
    val aiPaused: Boolean get() = aiAgent?.text("pausedReason") != null

    /** `PROMINENT` or an unknown value: a persistent notice. */
    val disclosureIsProminent: Boolean get() = root?.optJSONObject("aiTransparency")?.text("disclosureLevel") !in setOf("STANDARD", "MINIMAL")
}
