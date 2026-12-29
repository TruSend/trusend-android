package ai.trusend.sdk

import ai.trusend.sdk.api.OrgConfig
import android.icu.text.PluralRules
import android.icu.util.ULocale
import java.util.Locale
import org.json.JSONObject

/**
 * Interface texts from `assets/trusend/strings/<language>.json`.
 *
 * @param read returns the file of a language, `null` if there is none.
 */
internal class L10n(val language: String, read: (String) -> String?) {
    val locale: Locale = Locale.forLanguageTag(language)
    private val table = read(language)?.let(::parseObject) ?: JSONObject()
    private val english = if (language == "en") table else read("en")?.let(::parseObject) ?: JSONObject()

    /** Among the languages only Arabic is written right to left. */
    val isRightToLeft: Boolean get() = language == "ar"

    /** @param arguments strings and whole numbers, as the placeholders of the string demand. */
    fun text(key: String, vararg arguments: Any): String {
        val format = table.text(key) ?: english.text(key) ?: return key
        return if (arguments.isEmpty()) format else String.format(locale, format, *arguments)
    }

    /** A plural by its CLDR category. */
    fun count(key: String, count: Int): String {
        val forms = table.optJSONObject(key) ?: english.optJSONObject(key) ?: return key
        // The category belongs to the language whose table the string came from.
        val rules = PluralRules.forLocale(ULocale.forLanguageTag(if (table.has(key)) language else "en"))
        val format = forms.text(rules.select(count.toDouble())) ?: forms.text("other") ?: return key
        return String.format(locale, format, count)
    }

    companion object {
        private val languages = setOf(
            "ar", "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr", "hi", "hr", "hu", "it", "ja", "ko", "lt",
            "lv", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sr-Latn", "sv", "uk", "zh-Hans",
        )

        /** The SDK language for a BCP 47 tag: `ru-RU` → `ru`, `zh-CN` → `zh-Hans`, `sr` → `sr-Latn`. */
        fun match(tag: String): String? = when (val code = tag.split('-', '_').first().lowercase(Locale.ROOT)) {
            "zh" -> "zh-Hans"
            "sr" -> "sr-Latn"
            else -> code.takeIf(languages::contains)
        }

        /**
         * The first language with a dictionary: the app's own choice, then the one fixed in the dashboard
         * (`MANUAL`) or the device languages in order (`AUTO`), then the dashboard's fallback, then English.
         */
        fun choose(config: OrgConfig?, app: String?, device: List<String>): String {
            val general = config?.json?.optJSONObject("general")
            val fixed = general?.text("localeMode").equals("MANUAL", ignoreCase = true)
            val candidates = listOf(app) + (if (fixed) emptyList() else device) + general?.text("fallbackLocale")
            return candidates.firstNotNullOfOrNull { it?.let(::match) } ?: "en"
        }
    }
}
