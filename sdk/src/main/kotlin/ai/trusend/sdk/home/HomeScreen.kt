package ai.trusend.sdk.home

import ai.trusend.sdk.L10n
import ai.trusend.sdk.chat.Avatar
import ai.trusend.sdk.chat.BotMark
import ai.trusend.sdk.chat.Branding
import ai.trusend.sdk.chat.ChatConfig
import ai.trusend.sdk.chat.ConversationRow
import ai.trusend.sdk.chat.Icon
import ai.trusend.sdk.chat.IconButton
import ai.trusend.sdk.chat.Icons
import ai.trusend.sdk.chat.Label
import ai.trusend.sdk.chat.LinkLabel
import ai.trusend.sdk.chat.LocalFormats
import ai.trusend.sdk.chat.LocalLook
import ai.trusend.sdk.chat.Markdown
import ai.trusend.sdk.chat.Notice
import ai.trusend.sdk.chat.Radius
import ai.trusend.sdk.chat.ScreenHost
import ai.trusend.sdk.chat.TextButton
import ai.trusend.sdk.chat.style
import ai.trusend.sdk.chat.surface
import ai.trusend.sdk.chat.tap
import ai.trusend.sdk.sync.Destination
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun HomeScreen(session: HomeSession, scroll: ScrollState, host: ScreenHost, onLook: (isDark: Boolean) -> Unit) {
    // The room for the status next to the mark. It does not depend on what stands there.
    var room by remember { mutableIntStateOf(0) }
    LaunchedEffect(session.next) {
        session.next?.let {
            session.next = null
            host.go(it)
        }
    }
    Page(session, scroll, onLook, header = { HomeHeader(session, host, room) { room = it } }) {
        val (config, l10n) = session.config to session.l10n
        val muted = LocalLook.current.palette.mutedInk
        val status = status(session, room)
        if (!status.isInHeader) for (line in status.lines) Label(line, size = 12.sp, color = muted)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Label(greeting(config, l10n), Modifier.semantics { heading() }, 22.sp, weight = FontWeight.SemiBold)
            for (line in listOfNotNull(config.homeSubtitle, awayNote(config, l10n))) Label(line, color = muted)
        }
        if (config.helpEnabled) Help(session, host)
        if (session.core.clientRefusal != null) {
            Label(l10n.text("sdk.unavailable"), color = muted) // the articles are still there
        } else {
            Conversations(session, host)
            Starters(session, host)
        }
        if (config.isLoaded && !config.removeBranding) {
            Spacer(Modifier.weight(1f))
            Branding()
        }
    }
}

// region Header

private class ShownStatus(val lines: List<String>, val presence: ChatConfig.Availability?, val isInHeader: Boolean)

/** A status that does not fit next to the mark in whole (a large font, a long language) stands above the greeting. */
@Composable
private fun status(session: HomeSession, room: Int): ShownStatus {
    val status = HomeStatus.of(session.config, session.l10n, LocalFormats.current)
    val measurer = rememberTextMeasurer()
    val style = style(12.sp, LocalLook.current.palette.mutedInk)
    return ShownStatus(status.lines, status.presence, room == 0 || status.lines.all { measurer.measure(it, style, softWrap = false).size.width <= room })
}

@Composable
private fun RowScope.HomeHeader(session: HomeSession, host: ScreenHost, room: Int, onRoom: (Int) -> Unit) {
    val look = LocalLook.current
    val (config, palette) = session.config to look.palette
    val status = status(session, room)
    Row(Modifier.weight(1f).padding(start = 16.dp, top = 8.dp, bottom = 8.dp).semantics(mergeDescendants = true) { heading() }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        if (!config.minimalHeader) Box(Modifier.size(36.dp)) {
            CompanyMark(config)
            val dot = when (status.presence) {
                ChatConfig.Availability.ONLINE -> palette.online
                ChatConfig.Availability.IN_HOURS -> palette.warning
                ChatConfig.Availability.AWAY -> palette.offline
                null -> null
            }
            // On the edge of the mark, in a ring of the header color.
            if (dot != null) Box(Modifier.align(Alignment.BottomEnd).offset(2.dp, 2.dp).size(12.dp).background(palette.card, CircleShape), Alignment.Center) { Box(Modifier.size(8.dp).background(dot, CircleShape)) }
        }
        Column(Modifier.weight(1f).onSizeChanged { onRoom(it.width) }) {
            Label(config.companyName ?: look.l10n.text("chat.title"), weight = FontWeight.SemiBold, lines = 2)
            if (status.isInHeader) for (line in status.lines) Label(line, size = 12.sp, color = palette.mutedInk)
        }
    }
    host.back?.let { IconButton(Icons.Close, look.l10n.text("aria.close_chat"), Modifier.padding(end = 4.dp), onTap = it) }
}

/** The company, never a person: the logo, the first letter of the name, and without a name the mark of the product. */
@Composable
private fun CompanyMark(config: ChatConfig) {
    if (config.companyName == null && config.logoUrl == null) BotMark(36.dp) else Avatar(config.companyName.orEmpty(), config.logoUrl, 36.dp)
}

// endregion
// region Blocks

/** Search and three articles; if the dashboard hides them, one row that leads to the Help Center. */
@Composable
private fun Help(session: HomeSession, host: ScreenHost) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    if (!session.config.showSearch) return Card(listOf { LinkRow(l10n.text("navigation.help"), leading = { Icon(Icons.Book, 18.dp, palette.ink) }) { host.go(Route.Help()) } })
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // It looks like the field of the Help Center and leads to it: the search happens there.
        Row(
            Modifier.fillMaxWidth().tap { host.go(Route.Help(isSearch = true)) }.surface(RoundedCornerShape(Radius.control), palette.card).heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
            Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
        ) {
            Icon(Icons.Search, 16.dp, palette.mutedInk)
            Label(l10n.text("helpCenter.searchPlaceholder"), color = palette.mutedInk)
        }
        val rows = session.articles.map { article -> @Composable { LinkRow(article.title, weight = FontWeight.Normal) { host.go(Route.Article(article.slug)) } } }
        Card(rows + { LinkRow(l10n.text("home.help.browseAll")) { host.go(Route.Help()) } })
    }
}

@Composable
private fun Conversations(session: HomeSession, host: ScreenHost) {
    val look = LocalLook.current
    val l10n = look.l10n
    val rows = session.inbox.rows
    val isFirst = rows.isEmpty()
    val items = ArrayList<@Composable () -> Unit>()
    rows.take(HomeSession.FIRST_CONVERSATIONS).mapTo(items) { row -> { Conversation(row, session.config) { host.go(Route.Chat(Destination.Chat(row.chatId))) } } }
    if (rows.size > HomeSession.FIRST_CONVERSATIONS) items += { LinkRow(l10n.text("nav.allConversations")) { host.go(Route.Conversations) } }
    items += {
        // The only accent of the screen.
        val start: @Composable () -> Unit = { Box(Modifier.size(36.dp).background(look.accent, CircleShape), Alignment.Center) { Icon(Icons.Send, 18.dp, look.onAccent) } }
        LinkRow(
            l10n.text(if (isFirst) "home.quickActions.startChat" else "chatList.newConversation"), detail = if (isFirst) l10n.text("home.conversations.emptyDescription") else null, leading = start,
        ) { host.go(session.newConversation()) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!isFirst) SectionTitle(l10n.text("home.conversations.title"))
        Card(items)
    }
}

/** One line about the last message. */
internal fun preview(row: ConversationRow, l10n: L10n): String {
    val text = row.text?.let(Markdown::plain)?.ifBlank { null } ?: when {
        row.messageId == null -> return l10n.text("chatList.startHint")
        row.hasMedia -> l10n.text("reply.attachment")
        else -> l10n.text("reply.message")
    }
    return if (row.isOwn) l10n.text("chatList.youPrefix", text) else text
}

@Composable
private fun Conversation(row: ConversationRow, config: ChatConfig, onTap: () -> Unit) {
    val look = LocalLook.current
    val (l10n, palette) = look.l10n to look.palette
    val badge = row.badge
    Row(Modifier.fillMaxWidth().tap(onTap = onTap).heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        CompanyMark(config)
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(config.companyName ?: l10n.text("chat.title"), Modifier.weight(1f), weight = FontWeight.Medium, lines = 1)
                if (row.isResolved) Label(l10n.text("thread.resolved"), Modifier.background(palette.muted, CircleShape).padding(horizontal = 8.dp, vertical = 2.dp), 12.sp, palette.mutedInk, lines = 1)
                row.date?.let { Label(LocalFormats.current.age(it), size = 12.sp, color = palette.mutedInk, lines = 1) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(preview(row, l10n), Modifier.weight(1f), 12.sp, if (badge == null) palette.mutedInk else palette.ink, if (badge == null) FontWeight.Normal else FontWeight.Medium, lines = 1)
                if (badge != null) {
                    val said = l10n.count("chat.unreadMessages", row.unread)
                    Box(Modifier.background(look.accent, CircleShape).padding(horizontal = 6.dp, vertical = 1.dp).widthIn(min = 8.dp).clearAndSetSemantics { contentDescription = said }, Alignment.Center) {
                        Label(badge, size = 12.sp, color = look.onAccent, weight = FontWeight.Medium, lines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun Starters(session: HomeSession, host: ScreenHost) {
    val starters = remember(session.config, session.place) { session.config.starters.filter { it.isShown(session.place) } }
    if (starters.isEmpty()) return
    Card(starters.map { starter ->
        {
            val link = starter.action as? Starter.Action.Link
            LinkRow(LinkLabel.honest(starter.text, link?.url).toString(), weight = FontWeight.Normal, sign = if (link == null) Icons.Forward else Icons.Open, isBusy = session.opening == starter) {
                if (link == null) session.open(starter) else host.open(link.url)
            }
        }
    })
}

// endregion

@Composable
internal fun ConversationsScreen(session: HomeSession, scroll: ScrollState, host: ScreenHost, onLook: (isDark: Boolean) -> Unit) {
    val l10n = session.l10n
    Page(
        session, scroll, onLook, header = { BackHeader(l10n.text("home.conversations.title"), host) },
        footer = { TextButton(l10n.text("chatList.newConversation"), Modifier.fillMaxWidth()) { host.go(session.newConversation()) } },
    ) {
        val rows = session.inbox.rows
        when {
            rows.isNotEmpty() -> Card(rows.map { row -> { Conversation(row, session.config) { host.go(Route.Chat(Destination.Chat(row.chatId))) } } })
            session.isStuck -> Notice(Icons.Offline, l10n.text("connection.disconnected"), Modifier.fillMaxWidth(), button = l10n.text("error.retry")) { session.core.retry() }
            session.inbox.isSynced -> Notice(Icons.Chats, l10n.text("home.conversations.emptyDescription"), Modifier.fillMaxWidth())
            else -> Waiting()
        }
    }
}
