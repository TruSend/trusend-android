package ai.trusend.sdk.home

import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.chat.asDate
import ai.trusend.sdk.chat.asWeb
import ai.trusend.sdk.chat.list
import ai.trusend.sdk.chat.shown
import ai.trusend.sdk.flag
import ai.trusend.sdk.items
import ai.trusend.sdk.parseObject
import ai.trusend.sdk.text
import java.lang.Character.UnicodeScript
import java.util.Locale
import org.json.JSONObject

// Rules of Home and the Help Center. Nothing here touches Android.

// region Home

/** A row of Home with a ready action (`widget.conversationStarters`). */
internal data class Starter(val text: String, val action: Action, val pages: List<String> = emptyList()) {
    sealed interface Action {
        /** The chat with the text of the starter in the field; it is not sent. */
        data object Chat : Action

        data class Article(val slug: String) : Action

        data class Collection(val slug: String) : Action

        data class Link(val url: String) : Action
    }

    /**
     * @param screen the name from `setScreen`. In a pattern `*` stands for any characters, the rest is literal and case
     *   sensitive.
     */
    fun isShown(screen: String?): Boolean = pages.isEmpty() || (screen != null && pages.any { matches(it, screen) })

    companion object {
        /** `null` for an unknown action and for an action without its target. */
        fun from(json: JSONObject): Starter? {
            val action = json.optJSONObject("action")
            val found = when (action?.shown("type") ?: "OPEN_CHAT") {
                "OPEN_CHAT" -> Action.Chat
                "OPEN_ARTICLE" -> action?.shown("articleSlug")?.let(Action::Article)
                "OPEN_COLLECTION" -> action?.shown("collectionSlug")?.let(Action::Collection)
                "OPEN_URL" -> action?.shown("url").asWeb()?.let(Action::Link)
                else -> null
            }
            return Starter(json.shown("text") ?: return null, found ?: return null, json.optJSONArray("pages").items().filterIsInstance<String>().take(50))
        }

        private fun matches(pattern: String, name: String): Boolean {
            val parts = pattern.split('*')
            if (parts.size == 1) return pattern == name
            if (!name.startsWith(parts.first())) return false
            var at = parts.first().length
            for (part in parts.subList(1, parts.size - 1)) {
                val found = name.indexOf(part, at)
                if (found < 0) return false
                at = found + part.length
            }
            return name.length - at >= parts.last().length && name.endsWith(parts.last())
        }
    }
}

/**
 * The server knows no such article or collection, or it is not published. A failure of the network, 429 and 5xx say
 * nothing about it.
 */
internal val ApiException.isGone: Boolean get() = this is ApiException.Refused

/**
 * The line about the team being away is free text of the dashboard without translations: it is shown only when written in
 * the script of the interface language.
 */
internal object Script {
    private val cyrillic = setOf(UnicodeScript.CYRILLIC)
    private val byLanguage = mapOf(
        "ru" to cyrillic, "uk" to cyrillic, "bg" to cyrillic, "el" to setOf(UnicodeScript.GREEK), "ar" to setOf(UnicodeScript.ARABIC),
        "hi" to setOf(UnicodeScript.DEVANAGARI), "ko" to setOf(UnicodeScript.HANGUL), "zh" to setOf(UnicodeScript.HAN),
        "ja" to setOf(UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HAN),
    )

    /** At least half of the letters are its own. A text without letters claims nothing. */
    fun isWritten(text: String, language: String): Boolean {
        val own = byLanguage[language.substringBefore('-')] ?: setOf(UnicodeScript.LATIN)
        val letters = text.codePoints().toArray().filter(Character::isLetter)
        return letters.count { UnicodeScript.of(it) in own } * 2 >= letters.size
    }
}

// endregion
// region Help Center

internal data class HelpArticle(val slug: String, val title: String, val summary: String? = null) {
    companion object {
        fun from(json: JSONObject): HelpArticle? {
            return HelpArticle(json.shown("slug") ?: return null, json.shown("title") ?: return null, json.shown("description"))
        }
    }
}

/** @property next the cursor of the next page, returned to the server as it came; `null` is the end. */
internal class ArticlePage(val articles: List<HelpArticle>, val next: String?)

internal data class HelpCollection(val slug: String, val name: String, val icon: String?, val color: String?, val sections: List<Section>) {
    data class Section(val name: String, val articles: List<HelpArticle>)

    val count: Int get() = sections.sumOf { it.articles.size }

    companion object {
        /** `null` for a collection with nothing to read in it; sections without articles are dropped. */
        fun from(json: JSONObject): HelpCollection? {
            val sections = json.list("sections").map { Section(it.shown("name").orEmpty(), it.list("articles").mapNotNull(HelpArticle::from)) }.filter { it.articles.isNotEmpty() }
            if (sections.isEmpty()) return null
            // The dashboard may send the name of an icon ("rocket"): only a sign is shown.
            val icon = json.shown("icon")?.takeIf { it.codePointCount(0, it.length) <= MAX_SIGN && it.none { char -> char.code < 0x80 && char.isLetterOrDigit() } }
            return HelpCollection(json.shown("slug") ?: return null, json.shown("name") ?: return null, icon, json.shown("color"), sections)
        }

        /** An emoji of a family is seven code points. */
        private const val MAX_SIGN = 7

        /** The first articles of the collections in their order. */
        fun firstArticles(collections: List<HelpCollection>, limit: Int): List<HelpArticle> =
            collections.flatMap { it.sections }.flatMap { it.articles }.distinctBy { it.slug }.take(limit)
    }
}

/** The main screen of the Help Center, made of two answers: `/collections` and the first page of `/articles`. */
internal sealed interface HelpHome {
    data class Collections(val collections: List<HelpCollection>) : HelpHome

    data class Articles(val articles: List<HelpArticle>, val next: String?) : HelpHome {
        /** A cursor is not a snapshot: an article edited in between comes twice. */
        fun plus(page: ArticlePage) = Articles((articles + page.articles).distinctBy { it.slug }, page.next)
    }

    data object Failed : HelpHome

    companion object {
        /** `null` is a failed request. It is an error only when there is nothing to show. */
        fun of(collections: List<HelpCollection>?, page: ArticlePage?): HelpHome =
            if (!collections.isNullOrEmpty()) Collections(collections) else if (page != null) Articles(page.articles, page.next) else Failed

        /** The cursor has expired: the list is asked for once more from the first page. */
        fun isStale(error: ApiException): Boolean = (error as? ApiException.Refused)?.serverMessage == "INVALID_CURSOR"
    }
}

/** @property format `MARKDOWN`, `HTML`, `SLATE_JSON`. */
internal class Article(val title: String, val content: String, val format: String, val updatedAt: Long?) {
    companion object {
        private val html = Regex("""^\s*<h[12][^>]*>(.*?)</h[12]>\s*""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val markdown = Regex("""^\s*#{1,2}[ \t]+([^\n]*)\n*""")
        private val tag = Regex("<[^>]+>")

        fun from(json: JSONObject): Article? {
            val title = json.shown("title") ?: return null
            val format = json.shown("contentFormat")?.uppercase(Locale.ROOT) ?: "MARKDOWN"
            return Article(title, withoutTitle(json.text("content") ?: return null, title, format), format, json.shown("updatedAt").asDate())
        }

        /** The title already stands above the text: the first heading that repeats it is removed. */
        fun withoutTitle(content: String, title: String, format: String): String {
            val found = when (format) {
                "HTML" -> html.find(content)
                "MARKDOWN" -> markdown.find(content)
                else -> null
            } ?: return content
            val heading = found.groupValues[1]
            val repeats = heading.length < 1_000 && heading.replace(tag, "").trim().equals(title.trim(), ignoreCase = true)
            return if (repeats) content.substring(found.range.last + 1) else content
        }
    }
}

/** A frame of the AI answer (`POST /public/knowledge/answer`). */
internal sealed interface AnswerFrame {
    data object Started : AnswerFrame

    data class Source(val slug: String, val title: String) : AnswerFrame

    data class Text(val delta: String) : AnswerFrame

    data class Done(val fallback: Boolean) : AnswerFrame

    data class Error(val code: String, val retryable: Boolean) : AnswerFrame

    companion object {
        /** `null`: an unknown type or no required field. */
        fun from(json: JSONObject): AnswerFrame? = when (json.text("type")) {
            "Started" -> Started
            "SourceRef" -> json.shown("slug")?.let { slug -> json.shown("title")?.let { Source(slug, it) } }
            "TextDelta" -> json.text("delta")?.let(::Text)
            "Done" -> Done(json.flag("fallback"))
            "Error" -> json.text("code")?.let { Error(it, json.flag("retryable")) }
            else -> null
        }

        /** A line of the stream: a frame is one line `data: {…}`, the server does not split it. */
        fun from(line: String): AnswerFrame? = if (line.startsWith("data:")) parseObject(line.substring(5))?.let(::from) else null
    }
}

/** The AI answer in the search as its frames arrive. */
internal data class HelpAnswer(val text: String = "", val sources: List<HelpArticle> = emptyList(), val phase: Phase = Phase.STREAMING) {
    enum class Phase {
        STREAMING,
        DONE,

        /** The articles do not cover the question, or the answer was withdrawn: "Talk to a human" is left. */
        NO_ANSWER,

        /** Cut off or refused for now: "Retry". */
        FAILED,
    }

    fun plus(frame: AnswerFrame): HelpAnswer = when {
        phase != Phase.STREAMING -> this
        frame is AnswerFrame.Source -> copy(sources = (sources + HelpArticle(frame.slug, frame.title)).distinctBy { it.slug })
        frame is AnswerFrame.Text -> copy(text = (text + frame.delta).take(32_768))
        frame is AnswerFrame.Done -> if (frame.fallback || text.isBlank()) HelpAnswer(phase = Phase.NO_ANSWER) else copy(phase = Phase.DONE)
        // `content_policy` comes after the text too: what was shown goes away with the sources.
        frame is AnswerFrame.Error -> if (frame.retryable) copy(phase = Phase.FAILED) else HelpAnswer(phase = Phase.NO_ANSWER)
        else -> this
    }

    /** The stream has ended; without `Done` it was cut off. */
    fun ended(): HelpAnswer = if (phase == Phase.STREAMING) copy(phase = Phase.FAILED) else this
}

// endregion
