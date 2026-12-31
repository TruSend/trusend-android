package ai.trusend.sdk.api

import ai.trusend.sdk.flag
import ai.trusend.sdk.text
import org.json.JSONObject

/** Organization settings from `GET /public/sdk/config`. The core needs consent and language; screens read the rest. */
internal class OrgConfig(
    /** The whole `config` object. Never modified. */
    val json: JSONObject,
) {
    class Consent(
        /** The consent banner is on. Without it, decision records are not sent even on `setConsent`. */
        val enabled: Boolean,
        val privacyPolicyUrl: String,
        val text: String,
    )

    /** `ANONYMOUS` or `AUTHENTICATED`. A string: an unknown value does not break parsing. */
    val authMode: String = json.optJSONObject("install")?.text("authMode") ?: ""

    val consent: Consent = json.optJSONObject("consent").let {
        Consent(it?.flag("enabled") ?: false, it?.text("privacyPolicyUrl") ?: "", it?.text("text") ?: "")
    }

    /** The organization's switch for error reports, shared with the web widget. A missing field means on. */
    val errorReportingEnabled: Boolean = json.optJSONObject("general")?.opt("errorReportingEnabled") != false

    /**
     * Whether error reports may be sent. `null`: the visitor has not answered the consent banner yet.
     *
     * @param answer the storage consent; `null` until the visitor or the app has decided.
     */
    fun allowsReports(answer: Boolean?): Boolean? = if (!errorReportingEnabled) false else answer ?: if (consent.enabled) null else true

    companion object {
        /** djb2 over UTF-16 units in base36, as in the web widget and on the server. */
        fun consentHash(text: String): String = text.fold(5381) { hash, unit -> (hash * 33) xor unit.code }.toUInt().toString(36)
    }
}
