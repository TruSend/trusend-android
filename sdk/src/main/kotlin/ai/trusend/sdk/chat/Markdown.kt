package ai.trusend.sdk.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.em
import java.util.Locale

/**
 * Message markup: blocks line by line (headings, lists, quotes, code), then inline marks and links. The text comes from
 * the conversation, so the work is bounded: no input makes it grow faster than the text itself.
 */
internal object Markdown {
    /** @property marker of a list item; `null` is ordinary text, several lines of it. */
    class Block(val marker: String?, val text: AnnotatedString)

    private val heading = Regex("""^#{1,6}\s+""")
    private val bullet = Regex("""^[-*•]\s+""")
    private val number = Regex("""^\d{1,3}[.)]\s+""")

    fun blocks(text: String, ink: Color, onLink: (String) -> Unit = {}): List<Block> {
        val blocks = ArrayList<Block>()
        var lines = ArrayList<AnnotatedString>()
        fun flush() {
            if (lines.isEmpty()) return
            blocks += Block(null, buildAnnotatedString { lines.forEachIndexed { at, line -> if (at > 0) append('\n'); append(line) } })
            lines = ArrayList()
        }
        var inCode = false
        // Empty lines at the edges are left over from code fences and trailing line breaks.
        val source = text.replace("\r\n", "\n").split('\n').dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        for (raw in source) {
            val line = raw.trim()
            if (line.startsWith("```")) {
                inCode = !inCode
                continue
            }
            val item = if (inCode || blocks.size >= MAX_ROWS) null else bullet.find(line) ?: number.find(line)
            if (item != null) {
                flush()
                val marker = item.value.trim().let { if (it.first().isDigit()) it else "•" }
                blocks += Block(marker, Inline(line.substring(item.range.last + 1)).annotated(SpanStyle(), onLink))
                continue
            }
            lines += when {
                inCode -> AnnotatedString(raw, MONO)
                line.startsWith("#") && heading.containsMatchIn(line) -> Inline(line.replaceFirst(heading, "")).annotated(SpanStyle(fontWeight = FontWeight.Bold), onLink)
                line.startsWith(">") -> Inline(line.drop(1).trim()).annotated(SpanStyle(color = ink.copy(alpha = ink.alpha * 0.7f)), onLink)
                else -> Inline(raw).annotated(SpanStyle(), onLink)
            }
        }
        flush()
        return blocks
    }

    /** The links of a message: what they are called and where they lead. */
    fun links(text: String): List<Pair<String, String>> = blocks(text, Color.Unspecified).flatMap { block ->
        block.text.getLinkAnnotations(0, block.text.length).map { block.text.substring(it.start, it.end) to (it.item as LinkAnnotation.Url).url }
    }

    /** Text without markup as one line: a quote, a pinned message, a caption for TalkBack. */
    fun plain(text: String): String = blocks(text, Color.Unspecified)
        .joinToString(" ") { listOfNotNull(it.marker, it.text.text).joinToString(" ") }.split(Regex("""\s+""")).filter { it.isNotEmpty() }.joinToString(" ")

    private val MONO = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.92.em)

    /** One line: its text without marks, and for every character its style and link. */
    private class Inline(source: String) {
        private val text = StringBuilder()
        private val styles = ArrayList<Int>()
        private val links = ArrayList<String?>()

        init {
            parse(source, 0, null, 0)
            linkBare()
            if (links.any { it != null }) {
                // A direction control reverses how an address reads even from outside the link: a line with a link keeps
                // none. Lines without links keep theirs, right-to-left text may need them.
                for (at in text.indices.reversed()) {
                    if (!LinkLabel.turnsText(text[at])) continue
                    text.deleteCharAt(at)
                    styles.removeAt(at)
                    links.removeAt(at)
                }
                exposeTargets()
            }
        }

        private fun put(char: Char, style: Int, link: String?) {
            text.append(char)
            styles += style
            links += link
        }

        private fun parse(source: String, style: Int, link: String?, depth: Int) {
            /** Marks without a pair after some place have none further on either. */
            val unpaired = HashSet<String>()
            val brackets = if ('[' in source) pairs(source) else emptyMap()
            var at = 0
            while (at < source.length) {
                val char = source[at]
                if (char == '\\' && at + 1 < source.length && source[at + 1] in ESCAPABLE) {
                    put(source[at + 1], style, link)
                    at += 2
                    continue
                }
                if (depth < MAX_DEPTH) {
                    val next = when (char) {
                        '`' -> code(source, at, style, link, unpaired)
                        '[' -> if (link == null) link(source, at, brackets[at], style, depth) else null
                        '!' -> if (link == null && source.getOrNull(at + 1) == '[') link(source, at + 1, brackets[at + 1], style, depth) else null
                        '<' -> if (link == null) autolink(source, at, style) else null
                        '*', '_', '~' -> marked(source, at, style, link, depth, unpaired)
                        else -> null
                    }
                    if (next != null) {
                        at = next
                        continue
                    }
                }
                put(char, style, link)
                at += 1
            }
        }

        /** `[` to its `]`. */
        private fun pairs(source: String): Map<Int, Int> {
            val open = ArrayList<Int>()
            val pairs = HashMap<Int, Int>()
            var at = 0
            while (at < source.length) {
                when (source[at]) {
                    '\\' -> at += 1
                    '[' -> open += at
                    ']' -> open.removeLastOrNull()?.let { pairs[it] = at }
                }
                at += 1
            }
            return pairs
        }

        private fun code(source: String, at: Int, style: Int, link: String?, unpaired: MutableSet<String>): Int? {
            val fence = source.run(at)
            val end = if (fence in unpaired) -1 else closing(source, at + fence.length, fence) { true }
            if (end < 0) {
                unpaired += fence
                for (char in fence) put(char, style, link)
                return at + fence.length
            }
            for (char in source.substring(at + fence.length, end).let { if (it.isBlank()) it else it.trim() }) put(char, style or CODE, link)
            return end + fence.length
        }

        private fun link(source: String, at: Int, end: Int?, style: Int, depth: Int): Int? {
            if (end == null || source.getOrNull(end + 1) != '(') return null
            val address = target.matchAt(source, end + 1) ?: return null
            val url = openable(address.groupValues[1].removeSurrounding("<", ">").replace(escape, "$1"))
            // An address that leads nowhere the chat may open leaves only the text.
            parse(source.substring(at + 1, end), style, url, depth + 1)
            return address.range.last + 1
        }

        private fun autolink(source: String, at: Int, style: Int): Int? {
            val found = angled.matchAt(source, at) ?: return null
            val label = found.groupValues[1]
            val url = openable(if ("://" in label || label.startsWith("mailto:")) label else "mailto:$label") ?: return null
            for (char in label) put(char, style, url)
            return found.range.last + 1
        }

        private fun marked(source: String, at: Int, style: Int, link: String?, depth: Int, unpaired: MutableSet<String>): Int? {
            val run = source.run(at)
            val char = run[0]
            val after = source.getOrNull(at + run.length)
            val opens = after != null && !after.isWhitespace() && (char != '_' || source.getOrNull(at - 1)?.isLetterOrDigit() != true)
            if (opens) for (length in minOf(run.length, if (char == '~') 2 else 3) downTo (if (char == '~') 2 else 1)) {
                val mark = run.take(length)
                if (mark in unpaired) continue
                val start = at + run.length
                val end = closing(source, start, mark) { place ->
                    !source[place - 1].isWhitespace() && (char != '_' || source.getOrNull(place + length)?.isLetterOrDigit() != true)
                }
                if (end < 0) {
                    unpaired += mark
                    continue
                }
                // The rest of a longer run stays text: `****a**`.
                for (extra in run.drop(length)) put(extra, style, link)
                val added = if (char == '~') STRIKE else (if (length >= 2) BOLD else 0) or (if (length != 2) ITALIC else 0)
                parse(source.substring(start, end), style or added, link, depth + 1)
                return end + length
            }
            for (extra in run) put(extra, style, link)
            return at + run.length
        }

        private fun String.run(at: Int): String {
            var end = at
            while (end < length && this[end] == this[at]) end += 1
            return substring(at, end)
        }

        /** Where [mark] closes: a run of the same length, or the end of a triple one. */
        private fun closing(source: String, from: Int, mark: String, fits: (Int) -> Boolean): Int {
            var at = from
            while (at < source.length) {
                val char = source[at]
                if (char == '\\' && mark[0] != '`') {
                    at += 2
                    continue
                }
                if (char != mark[0]) {
                    at += 1
                    continue
                }
                var end = at
                while (end < source.length && source[end] == char) end += 1
                if (at > from && (end - at == mark.length || (end - at == 3 && char != '`')) && fits(end - mark.length)) return at
                at = end
            }
            return -1
        }

        /** A bare address is a link too: the bot and agents write them as is. */
        private fun linkBare() {
            for (match in address.findAll(text)) {
                if (links[match.range.first] != null) continue
                var label = match.value.trimEnd(*TRAILING)
                // A bracket closed outside the address is not its part, one opened inside is.
                while (label.endsWith(')') && label.count { it == ')' } > label.count { it == '(' }) label = label.dropLast(1).trimEnd(*TRAILING)
                val url = openable(
                    when {
                        "://" in label -> label
                        '@' in label && '/' !in label -> "mailto:$label"
                        else -> "https://$label"
                    },
                ) ?: continue
                for (at in match.range.first until match.range.first + label.length) links[at] = url
            }
        }

        /**
         * A link whose text names another site gets the real one after it ([LinkLabel]). Links that touch are read as one
         * text, the way they look: two halves of a name may lead to two addresses.
         */
        private fun exposeTargets() {
            var end = links.size
            // The word the last link stood in, read once for all the links in it: it may be as long as the message.
            var word = end..<end
            var named = LinkLabel.Named("")
            while (end > 0) {
                if (links[end - 1] == null) {
                    end -= 1
                    continue
                }
                var start = end
                while (start > 0 && links[start - 1] != null) start -= 1
                val urls = links.subList(start, end).filterNotNull().distinct()
                // Checked alone, then with the plain text that touches it: a name may be finished outside the link.
                var place = end
                val note = LinkLabel.disguise(LinkLabel.Named(text.substring(start, end)), urls) ?: run {
                    if (start < word.first) {
                        var first = start
                        while (first > 0 && !text[first - 1].isWhitespace()) first -= 1
                        while (place < text.length && !text[place].isWhitespace()) place += 1
                        word = first..<place
                        named = LinkLabel.Named(text.substring(first, place))
                    }
                    place = word.last + 1
                    LinkLabel.disguise(named, urls)
                }
                if (note != null) {
                    val (style, link) = styles[end - 1] to links[end - 1]
                    text.insert(place, note)
                    styles.addAll(place, note.map { style })
                    links.addAll(place, note.map { link })
                    if (place <= word.last) word = word.first..word.last + note.length
                }
                end = start
            }
        }

        fun annotated(base: SpanStyle, onLink: (String) -> Unit): AnnotatedString = buildAnnotatedString {
            pushStyle(base)
            var at = 0
            while (at < text.length) {
                var end = at
                while (end < text.length && styles[end] == styles[at] && links[end] == links[at]) end += 1
                val (style, link) = styles[at] to links[at]
                val lines = listOfNotNull(TextDecoration.LineThrough.takeIf { style and STRIKE != 0 }, TextDecoration.Underline.takeIf { link != null })
                val span = SpanStyle(
                    fontWeight = FontWeight.Bold.takeIf { style and BOLD != 0 }, fontStyle = FontStyle.Italic.takeIf { style and ITALIC != 0 },
                    textDecoration = TextDecoration.combine(lines).takeIf { lines.isNotEmpty() },
                ).let { if (style and CODE != 0) it.merge(MONO) else it }
                val piece = text.substring(at, end)
                if (link != null) {
                    withLink(LinkAnnotation.Url(link, TextLinkStyles(span)) { onLink(link) }) { append(piece) }
                } else {
                    withStyle(span) { append(piece) }
                }
                at = end
            }
        }
    }

    private const val MAX_DEPTH = 8

    /** Each item of a list is a row on the screen. After these the rest stays one text, as written. */
    private const val MAX_ROWS = 500
    private const val BOLD = 1
    private const val ITALIC = 2
    private const val CODE = 4
    private const val STRIKE = 8
    private const val ESCAPABLE = "\\`*_{}[]()#+-.!~>|<\"'$%&,/:;=?@^"
    private val TRAILING = ".,;:!?'\"»”’…*_~]}>".toCharArray()
    private val escape = Regex("""\\([\\()<>_*~\[\]])""")

    /** `(address "title")`; the address may hold one level of brackets. */
    private val target = Regex("""\(\s{0,9}(<[^<>\n]{0,2048}>|(?:[^\s()\\]|\\.|\([^\s()]{0,2048}\)){0,2048})(?:\s{1,9}(?:"[^"]{0,512}"|'[^']{0,512}'))?\s{0,9}\)""")
    private val angled = Regex("""<((?:https?://|mailto:)[^\s<>]{1,2048}|[\w.+-]{1,64}@[\w-]{1,63}(?:\.[\w-]{1,63}){1,8})>""", RegexOption.IGNORE_CASE)

    /** Without a scheme only well-known endings: `node.js` and `file.txt` are not sites. */
    private val address = Regex(
        """https?://[^\s<>"]{1,2048}|(?<![\w@.-])(?:[\w.+-]{1,64}@[\w-]{1,63}(?:\.[\w-]{1,63}){1,8}|(?:www\.[\w-]{1,63}(?:\.[\w-]{1,63}){1,8}|[a-z0-9-]{1,63}(?:\.[a-z0-9-]{1,63}){0,4}\.""" +
            """(?:com|org|net|edu|gov|io|ai|app|dev|co|me|info|shop|store|online|site|ru|ua|de|fr|es|it|pl|nl|uk|us|eu|ca|au|br|in|jp|cn|kz|by|ge|tr|se|no|fi|dk|cz|at|ch|be|pt|gr|ro|hu|bg|lt|lv|ee|sk|si|hr|rs))""" +
            """(?![\w-]|\.\w)(?:[/?#][^\s<>"]{0,2048})?)""",
        RegexOption.IGNORE_CASE,
    )

    /** Only these go out of the chat. A web address is taken in its canonical form. */
    private fun openable(url: String): String? = when (url.substringBefore(':', "").lowercase(Locale.ROOT)) {
        "http", "https" -> url.asWeb()
        "mailto", "tel" -> url
        else -> null
    }
}
