package ai.trusend.sdk.chat

import java.net.IDN
import java.net.URLDecoder
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * A link whose text names one site while its address leads to another, or to a phone or a mailbox: the classic disguise.
 * The text stays as written, and the real address is added after it. Nothing in the chat shows an address otherwise.
 */
internal object LinkLabel {
    /** Direction controls: inside a link text they reverse how an address reads on screen. */
    fun turnsText(char: Char): Boolean = char in '\u202A'..'\u202E' || char in '\u2066'..'\u2069'

    /** Anything that reads as a site: a false match only adds an address to a link. */
    private val site = Regex("""[\p{L}\p{N}-]{1,63}(?:\.[\p{L}\p{N}-]{1,63}){0,8}\.\p{L}[\p{L}\p{N}-]{1,62}""")

    private fun bare(host: String): String = host.removePrefix("www.")

    private fun ascii(host: String): String = if (host.all { it < '\u0080' }) host else try {
        IDN.toASCII(host)
    } catch (_: RuntimeException) {
        host
    }

    private fun decoded(text: String): String = try {
        URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        text
    }

    /** The text of a link and the sites it names. */
    class Named(label: String) {
        /** Invisible characters split a name without changing how it reads: the text is checked without them. */
        val seen = label.filter { Character.getType(it) != Character.FORMAT.toInt() }
        val sites by lazy { site.findAll(seen).map { bare(ascii(it.value.lowercase(Locale.ROOT))) }.distinct().toList() }
    }

    /** Where an address leads: how to show it, and its sites. A phone has none, a letter may go to several mailboxes. */
    private class Target(val shown: String, val sites: List<String>, val isWeb: Boolean)

    private fun target(url: String): Target? {
        val scheme = url.substringBefore(':').lowercase(Locale.ROOT)
        if (scheme != "mailto" && scheme != "tel") return url.toHttpUrlOrNull()?.let { bare(it.host) }?.let { Target(it, listOf(it), isWeb = true) }
        // As written in the address, percent-encoded: a decoded one could carry a text of its own.
        val path = url.substringAfter(':').trimStart('/').substringBefore('#')
        // `mailto:?to=`, `cc` and `bcc` name recipients too.
        val fields = if (scheme == "mailto") path.substringAfter('?', "").split('&') else emptyList()
        val recipients = fields.filter { decoded(it.substringBefore('=')).lowercase(Locale.ROOT) in setOf("to", "cc", "bcc") }.map { it.substringAfter('=', "") }
        val shown = (listOf(path.substringBefore('?')) + recipients).filter { it.isNotEmpty() }.joinToString(",")
        if (shown.isEmpty()) return null
        // Each recipient on its own: one that does not decode or has no `@` hides none of the others and counts as a
        // foreign site, an empty name that matches nothing.
        val boxes = shown.split(',', ';').flatMap { decoded(it).split(',', ';') }.filter { it.isNotEmpty() }
        return Target(shown, boxes.map { bare(it.lowercase(Locale.ROOT).substringAfterLast('@', "")) }, isWeb = false)
    }

    /**
     * ` (real.site)` when the text names another site, or the address hides its site behind a name before `@`; `null`
     * when the text is honest or names none. Several addresses: links that stand side by side read as one text. A phone
     * or a mailbox behind the name of a site is shown whole, unless the text already has it.
     */
    fun disguise(label: Named, urls: List<String>): String? {
        val real = urls.mapNotNull(::target).filter { it.isWeb || it.shown !in label.seen }
        if (real.isEmpty()) return null
        // A page of the same site under another subdomain is not a disguise.
        fun same(one: String, other: String) = one == other || one.endsWith(".$other") || other.endsWith(".$one")
        val foreign = label.sites.any { name -> real.any { it.sites.isEmpty() || it.sites.any { site -> !same(name, site) } } }
        val hidden = urls.any { url -> url.toHttpUrlOrNull()?.let { it.username.isNotEmpty() || it.password.isNotEmpty() } == true }
        return if (foreign || hidden) real.map { it.shown }.distinct().joinToString(", ", " (", ")") else null
    }

    fun honest(label: String, url: String?): String {
        val plain = label.filterNot(::turnsText)
        return plain + (url?.let { disguise(Named(plain), listOf(it)) } ?: "")
    }
}
