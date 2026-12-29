package ai.trusend.sdk.home

import ai.trusend.sdk.chat.Announcer
import ai.trusend.sdk.chat.ButtonKind
import ai.trusend.sdk.chat.Dot
import ai.trusend.sdk.chat.ErrorLine
import ai.trusend.sdk.chat.Field
import ai.trusend.sdk.chat.Fields
import ai.trusend.sdk.chat.HtmlArticle
import ai.trusend.sdk.chat.Icon
import ai.trusend.sdk.chat.IconButton
import ai.trusend.sdk.chat.Icons
import ai.trusend.sdk.chat.Label
import ai.trusend.sdk.chat.Line
import ai.trusend.sdk.chat.LinkText
import ai.trusend.sdk.chat.LocalFormats
import ai.trusend.sdk.chat.LocalLook
import ai.trusend.sdk.chat.Look
import ai.trusend.sdk.chat.Markdown
import ai.trusend.sdk.chat.Notice
import ai.trusend.sdk.chat.Radius
import ai.trusend.sdk.chat.RichText
import ai.trusend.sdk.chat.ScreenHost
import ai.trusend.sdk.chat.Slate
import ai.trusend.sdk.chat.Submit
import ai.trusend.sdk.chat.TextButton
import ai.trusend.sdk.chat.announces
import ai.trusend.sdk.chat.overflow
import ai.trusend.sdk.chat.style
import ai.trusend.sdk.chat.surface
import ai.trusend.sdk.chat.tap
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun HelpScreen(session: HelpSession, scroll: ScrollState, host: ScreenHost, onLook: (isDark: Boolean) -> Unit) {
    Page(session, scroll, onLook, header = { BackHeader(session.l10n.text("navigation.help"), host) }) {
        SearchField(session)
        // The answer stands above what was being read: the person comes to it.
        LaunchedEffect(session.question) { if (session.question != null) scroll.animateScrollTo(0) }
        if (session.question != null) Answer(session, host)
        Results(session, host)
    }
}

// region Search

@Composable
private fun SearchField(session: HelpSession) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    val touches = remember { MutableInteractionSource() }
    val isFocused by touches.collectIsFocusedAsState()
    LaunchedEffect(session) { snapshotFlow { session.field.text.toString() }.collect(session::typed) }
    LaunchedEffect(session) {
        if (!session.wantsField) return@LaunchedEffect
        session.wantsField = false
        focus.requestFocus()
    }
    val hint = l10n.text("helpCenter.searchPlaceholder")
    Row(
        Modifier.fillMaxWidth().surface(RoundedCornerShape(Radius.control), palette.card, if (isFocused) palette.ink else palette.border).heightIn(min = 48.dp).padding(start = 14.dp),
        Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
    ) {
        Icon(Icons.Search, 16.dp, palette.mutedInk)
        BasicTextField(
            session.field, Modifier.weight(1f).padding(vertical = 8.dp).focusRequester(focus).semantics { contentDescription = hint },
            inputTransformation = InputTransformation.maxLength(HelpSession.MAX_QUERY), textStyle = style(16.sp, palette.ink), interactionSource = touches, cursorBrush = SolidColor(palette.ink),
            lineLimits = TextFieldLineLimits.SingleLine, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            onKeyboardAction = {
                manager.clearFocus()
                session.submit()
            },
            decorator = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (session.field.text.isEmpty()) Label(hint, Modifier.clearAndSetSemantics { }, 16.sp, palette.mutedInk, lines = 1)
                    inner()
                }
            },
        )
        if (session.field.text.isEmpty()) Box(Modifier.size(4.dp)) else IconButton(Icons.Close, l10n.text("common.close"), size = 16.dp, color = palette.mutedInk, onTap = session::clear)
    }
}

@Composable
private fun Results(session: HelpSession, host: ScreenHost) {
    val look = LocalLook.current
    val l10n = look.l10n
    val manager = LocalFocusManager.current
    val ask = { query: String ->
        manager.clearFocus()
        session.ask(query)
    }
    when (val search = session.search) {
        HelpSession.Search.Idle -> Browse(session, host)
        HelpSession.Search.Loading -> Waiting()
        is HelpSession.Search.Failed -> Notice(Icons.Alert, l10n.text("helpCenter.searchError"), Modifier.fillMaxWidth(), button = l10n.text("helpCenter.retry")) { session.find(search.query) }
        is HelpSession.Search.Found -> {
            val canAsk = session.canAsk(search.query)
            if (search.articles.isEmpty()) {
                val button = l10n.text(if (canAsk) "helpCenter.askAi" else "helpCenter.askUs")
                return Notice(Icons.Search, l10n.text("helpCenter.noResults"), Modifier.fillMaxWidth().semantics { announces(l10n.text("helpCenter.noResults")) }, l10n.text("helpCenter.noResultsFor", search.query), button) {
                    if (canAsk) ask(search.query) else host.go(Route.Chat(prefill = search.query))
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val count = l10n.count("helpCenter.searchResultsCount", search.articles.size)
                SectionTitle(count, Modifier.semantics { announces(count) })
                val rows = ArrayList<@Composable () -> Unit>()
                if (canAsk) rows += { LinkRow(l10n.text("helpCenter.askAiAbout", search.query), leading = { Icon(Icons.Ai, 18.dp, look.palette.ink) }) { ask(search.query) } }
                search.articles.mapTo(rows) { { ArticleRow(it, host) } }
                Card(rows)
            }
        }
    }
}

@Composable
private fun ArticleRow(article: HelpArticle, host: ScreenHost) = LinkRow(article.title, detail = article.summary, weight = FontWeight.Normal) { host.go(Route.Article(article.slug)) }

// endregion
// region Articles

@Composable
private fun Browse(session: HelpSession, host: ScreenHost) {
    val l10n = LocalLook.current.l10n
    when (val home = session.home) {
        null -> Waiting()
        HelpHome.Failed -> Notice(Icons.Alert, l10n.text("helpCenter.loadError"), Modifier.fillMaxWidth(), button = l10n.text("helpCenter.retry"), onTap = session::load)
        is HelpHome.Collections -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { for (collection in home.collections) CollectionCard(collection, session, host) }
        is HelpHome.Articles -> {
            if (home.articles.isEmpty()) {
                return Notice(Icons.Book, l10n.text("helpCenter.emptyTitle"), Modifier.fillMaxWidth(), l10n.text("helpCenter.emptyDescription"), l10n.text("helpCenter.askUs")) { host.go(Route.Chat()) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle(l10n.count("helpCenter.articleCount", home.articles.size))
                Card(home.articles.map { { ArticleRow(it, host) } })
            }
            if (home.next != null) TextButton(l10n.text("helpCenter.showMore"), Modifier.fillMaxWidth(), ButtonKind.TONAL, busy = session.isLoadingMore, onTap = session::loadMore)
        }
    }
}

/** The row with the name folds and unfolds the articles under it. */
@Composable
private fun CollectionCard(collection: HelpCollection, session: HelpSession, host: ScreenHost) {
    val look = LocalLook.current
    val isOpen = collection.slug in session.expanded
    val toggle = { session.toggle(collection.slug) }
    val rows = ArrayList<@Composable () -> Unit>()
    rows += {
        val state = Modifier.semantics { if (isOpen) collapse { toggle(); true } else expand { toggle(); true } }
        val mark: (@Composable () -> Unit)? = collection.icon?.let { sign ->
            {
                Box(Modifier.size(36.dp).background(Look.color(collection.color)?.copy(alpha = 0.12f) ?: look.palette.muted, CircleShape).clearAndSetSemantics { }, Alignment.Center) { Label(sign, size = with(LocalDensity.current) { 16.dp.toSp() }, lines = 1) }
            }
        }
        LinkRow(
            collection.name, state, look.l10n.count("helpCenter.articleCount", collection.count), FontWeight.SemiBold, sign = if (isOpen) Icons.Fold else Icons.Chevron, leading = mark, onTap = toggle,
        )
    }
    if (isOpen) for (section in collection.sections) section.articles.forEachIndexed { index, article ->
        rows += {
            // A name of the only section says nothing. It stands in one row with its first article: no line between them.
            if (index == 0 && collection.sections.size > 1 && section.name.isNotEmpty()) SectionTitle(section.name, Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp))
            ArticleRow(article, host)
        }
    }
    Card(rows)
}

// endregion
// region AI answer

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Answer(session: HelpSession, host: ScreenHost) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val question = session.question ?: return
    val answer = session.answer
    val human = @Composable { TextButton(l10n.text("ai.answer.resolved.needHuman"), kind = ButtonKind.TONAL) { host.go(Route.Chat(prefill = question)) } }
    Column(Modifier.fillMaxWidth().surface(RoundedCornerShape(Radius.card), palette.card).padding(14.dp), Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Ai, 14.dp, palette.mutedInk)
            Label(l10n.text("ai.answer.label"), size = 12.sp, color = palette.mutedInk, weight = FontWeight.Medium)
            if (answer.phase == HelpAnswer.Phase.STREAMING) Dot(look.accent, pulses = true)
        }
        Label(question, Modifier.fillMaxWidth(), weight = FontWeight.SemiBold, align = TextAlign.Unspecified)
        // TalkBack does not read a text in pieces: it gets the whole of it when it is ready.
        if (answer.text.isNotEmpty()) SelectionContainer { RichText(answer.text, palette.ink, host) }
        when (answer.phase) {
            HelpAnswer.Phase.STREAMING -> Unit
            HelpAnswer.Phase.NO_ANSWER -> {
                Label(l10n.text("ai.answer.noAnswer"), Modifier.semantics { announces(l10n.text("ai.answer.noAnswer")) }, color = palette.mutedInk)
                human()
            }
            HelpAnswer.Phase.FAILED -> {
                ErrorLine(l10n.text("ai.answer.error"), Modifier.semantics { announces(l10n.text("ai.answer.error")) })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(l10n.text("ai.answer.retry")) { session.ask(question) }
                    human()
                }
            }
            HelpAnswer.Phase.DONE -> {
                var news by remember(answer) { mutableStateOf(Markdown.plain(answer.text)) }
                Announcer(news) { news = "" }
                if (answer.sources.isNotEmpty()) Column {
                    Label(l10n.text("ai.answer.sources"), size = 12.sp, color = palette.mutedInk, weight = FontWeight.Medium)
                    for (source in answer.sources) LinkText(source.title, Modifier.heightIn(min = 48.dp), 14.sp) { host.go(Route.Article(source.slug)) }
                }
                val said = l10n.text(if (session.isResolved) "ai.answer.resolved.thanks" else "ai.answer.resolved.prompt")
                Label(said, if (session.isResolved) Modifier.semantics { announces(said) } else Modifier, color = palette.mutedInk)
                if (!session.isResolved) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(l10n.text("ai.answer.resolved.yes"), kind = ButtonKind.TONAL) { session.isResolved = true }
                    human()
                }
            }
        }
    }
}

// endregion
// region Article

@Composable
internal fun ArticleScreen(session: ArticleSession, scroll: ScrollState, host: ScreenHost, onLook: (isDark: Boolean) -> Unit) {
    Page(session, scroll, onLook, header = { BackHeader(session.l10n.text("navigation.help"), host) }, isCard = true) {
        val look = LocalLook.current
        val l10n = look.l10n
        val article = session.article
        if (article == null) {
            if (session.hasFailed) Notice(Icons.Alert, l10n.text("helpCenter.articleError"), Modifier.fillMaxWidth(), button = l10n.text("helpCenter.retry"), onTap = session::load) else Waiting()
            return@Page
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Label(article.title, Modifier.fillMaxWidth().semantics { heading() }, 22.sp, weight = FontWeight.SemiBold, align = TextAlign.Unspecified)
            article.updatedAt?.let { Label(l10n.text("helpCenter.updated", LocalFormats.current.date(it)), size = 12.sp, color = look.palette.mutedInk) }
        }
        if (article.format == "HTML") {
            HtmlArticle(article.content, host, Modifier.fillMaxWidth(), margin = "0")
        } else {
            SelectionContainer { RichText(if (article.format == "SLATE_JSON") Slate.plainText(article.content) else article.content, look.palette.ink, host) }
        }
        Line()
        Vote(session)
        TextButton(l10n.text("helpCenter.stillNeedHelp"), kind = ButtonKind.TONAL) { host.go(Route.Chat()) }
    }
}

@Composable
private fun Vote(session: ArticleSession) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val vote = session.vote
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (vote == null) {
                Label(l10n.text("helpCenter.feedback.prompt"), Modifier.weight(1f, fill = false), weight = FontWeight.Medium)
            } else {
                val thanks = l10n.text("helpCenter.feedback.thanks")
                Icon(if (vote) Icons.Up else Icons.ThumbDown, 16.dp, palette.ink)
                Label(thanks, Modifier.weight(1f, fill = false).semantics { announces(thanks) }, color = palette.mutedInk)
            }
        }
        if (vote == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(l10n.text("helpCenter.feedback.yes"), kind = ButtonKind.OUTLINE, icon = Icons.Up) { session.rate(true) }
            TextButton(l10n.text("helpCenter.feedback.no"), kind = ButtonKind.OUTLINE, icon = Icons.ThumbDown) { session.rate(false) }
            VoteFailure(session)
        }
        if (session.asksComment) Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val hint = l10n.text("helpCenter.feedback.commentPlaceholder")
            Box(Modifier.weight(1f)) {
                Fields(listOf(Field(ArticleSession.COMMENT, hint, "TEXTAREA", required = false, placeholder = hint)), session.comment, isPill = true, submit = Submit(l10n.text("helpCenter.feedback.commentSubmit"), session::sendComment))
            }
            VoteFailure(session)
        }
    }
}

/** An error is a mark, the reason is behind a tap. */
@Composable
private fun VoteFailure(session: ArticleSession) {
    if (!session.voteFailed) return
    val look = LocalLook.current
    val reason = look.l10n.text("helpCenter.feedback.error")
    var isOpen by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(16.dp)) {
            Box(Modifier.overflow(44.dp).tap { isOpen = !isOpen }.semantics { announces(reason) }, Alignment.Center) { Icon(Icons.Alert, 16.dp, look.palette.destructive) }
        }
        if (isOpen) Label(reason, Modifier.clearAndSetSemantics { }, 12.sp, look.palette.destructive)
    }
}

// endregion
