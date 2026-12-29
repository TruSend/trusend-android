package ai.trusend.sdk.home

import ai.trusend.sdk.Core
import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.chat.FormState
import ai.trusend.sdk.chat.ScreenSession
import ai.trusend.sdk.chat.attempt
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The Help Center without its views.
 *
 * @param collection the one that is open from the start.
 * @property wantsField the person came for the search: the field takes the focus once.
 */
internal class HelpSession(core: Core, texts: Texts, collection: String? = null, var wantsField: Boolean = false) : ScreenSession(core, texts) {
    sealed interface Search {
        data object Idle : Search
        data object Loading : Search
        data class Failed(val query: String) : Search
        data class Found(val query: String, val articles: List<HelpArticle>) : Search
    }

    /** `null` while it is being loaded. */
    var home by mutableStateOf<HelpHome?>(null)
        private set
    var expanded by mutableStateOf(setOfNotNull(collection))
        private set
    var isLoadingMore by mutableStateOf(false)
        private set

    val field = TextFieldState()
    var search by mutableStateOf<Search>(Search.Idle)
        private set

    /** The question [answer] is about. */
    var question by mutableStateOf<String?>(null)
        private set
    var answer by mutableStateOf(HelpAnswer())
        private set

    /** The visitor said the answer helped. */
    var isResolved by mutableStateOf(false)

    private var searching: Job? = null
    private var answering: Job? = null

    init {
        load()
    }

    /** The question and the answer to it are the previous person's, the articles are everybody's. */
    override fun forgetVisitor() {
        clear()
    }

    // region Articles

    fun load() {
        home = null
        scope.launch {
            // Both at once: the flat list is needed without collections and when they did not come.
            val found = coroutineScope {
                val collections = async { attempt { core.collections() } }
                val page = async { attempt { core.articles() } }
                HelpHome.of(collections.await(), page.await())
            }
            // There is no reason to fold the only one.
            if (found is HelpHome.Collections && found.collections.size == 1) expanded = expanded + found.collections[0].slug
            home = found
        }
    }

    fun toggle(slug: String) {
        expanded = if (slug in expanded) expanded - slug else expanded + slug
    }

    fun loadMore() {
        val shown = home as? HelpHome.Articles ?: return
        val cursor = shown.next ?: return
        if (isLoadingMore) return
        isLoadingMore = true
        scope.launch {
            val page = try {
                core.articles(cursor)
            } catch (error: ApiException) {
                // The mark of the place has expired: the first page once, merged into what is shown.
                if (HelpHome.isStale(error)) attempt { core.articles() } else null
            }
            home = if (page == null) shown.copy(next = null) else shown.plus(page)
            isLoadingMore = false
        }
    }

    // endregion
    // region Search

    private var typed = ""

    /** The text in the field changed. */
    fun typed(text: String) {
        val query = text.trim()
        if (query == typed) return
        typed = query
        find(query)
    }

    fun find(query: String) {
        searching?.cancel()
        if (query.length < MIN_QUERY) {
            search = Search.Idle
            return
        }
        searching = scope.launch {
            delay(PAUSE)
            // Earlier results stay until the new ones come: the list does not blink on every letter.
            if (search !is Search.Found) search = Search.Loading
            search = attempt { core.search(query) }?.let { Search.Found(query, it) } ?: Search.Failed(query)
        }
    }

    /** The search was submitted from the keyboard. */
    fun submit() {
        val query = field.text.trim().toString()
        if (query.length >= MIN_QUERY && canAsk(query)) ask(query)
    }

    fun clear() {
        searching?.cancel()
        answering?.cancel()
        field.clearText()
        typed = ""
        search = Search.Idle
        question = null
    }

    // endregion
    // region AI answer

    /** A question that already has its answer on the screen is not offered again. */
    fun canAsk(query: String): Boolean = config.aiAnswers && query != question

    fun ask(query: String) {
        answering?.cancel()
        question = query
        answer = HelpAnswer()
        isResolved = false
        answering = scope.launch {
            core.answer(query, l10n.language).collect { answer = answer.plus(it) }
            answer = answer.ended()
        }
    }

    // endregion

    companion object {
        const val MIN_QUERY = 2

        /** What the server accepts. */
        const val MAX_QUERY = 500
        const val PAUSE = 300L
    }
}

/** An article on a screen of its own, without its views. */
internal class ArticleSession(core: Core, texts: Texts, private val slug: String) : ScreenSession(core, texts) {
    var article by mutableStateOf<Article?>(null)
        private set
    var hasFailed by mutableStateOf(false)
        private set

    var vote by mutableStateOf(core.votes[slug])
        private set
    val comment = FormState()

    /** After "no" the visitor may say what was missing. */
    var asksComment by mutableStateOf(false)
        private set
    var voteFailed by mutableStateOf(false)
        private set

    /** Whose vote is on the screen: the second step of a visitor change does not take the next person's. */
    private var owner = core.inputEpoch

    init {
        load()
    }

    fun load() {
        hasFailed = false
        scope.launch {
            try {
                article = core.article(slug)
            } catch (_: ApiException) {
                hasFailed = true
            }
        }
    }

    override fun forgetVisitor() {
        if (owner == core.inputEpoch) return
        owner = core.inputEpoch
        vote = null
        asksComment = false
        voteFailed = false
        comment.values.clear()
    }

    /** The vote is shown at once and taken back if it did not get through. */
    fun rate(isHelpful: Boolean) {
        vote = isHelpful
        asksComment = !isHelpful
        send(isHelpful, null) { vote = null }
    }

    /** The second request replaces the vote with the same one and a comment. */
    fun sendComment() {
        val text = comment.value(COMMENT).ifEmpty { return }
        asksComment = false
        send(false, text) { asksComment = true }
    }

    private fun send(isHelpful: Boolean, text: String?, undo: () -> Unit) {
        voteFailed = false
        val sender = owner
        scope.launch {
            try {
                core.rate(slug, isHelpful, text)
                if (sender == owner) core.votes[slug] = isHelpful
            } catch (_: ApiException) {
                if (sender != owner) return@launch
                voteFailed = true
                undo()
            }
        }
    }

    companion object {
        /** The name of the field in [comment]. */
        const val COMMENT = "comment"
    }
}
