package ai.trusend.sdk.sync

import ai.trusend.sdk.Clock
import ai.trusend.sdk.UpdateEnvelope
import ai.trusend.sdk.asWhole
import ai.trusend.sdk.encoded
import ai.trusend.sdk.flag
import ai.trusend.sdk.items
import ai.trusend.sdk.loggedCode
import ai.trusend.sdk.objects
import ai.trusend.sdk.parseObject
import ai.trusend.sdk.rsocket.RSocketException
import ai.trusend.sdk.rsocket.SyncChannel
import ai.trusend.sdk.text
import ai.trusend.sdk.triggers.ProactiveSend
import ai.trusend.sdk.whole
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

internal sealed class SyncException(message: String) : Exception(message, null, false, false) {
    /** There is no connection, or it changed while the request was in flight. */
    data object Offline : SyncException("offline")

    /** A response with `success: false`. The server names the reason in `errorCode`, `code` or `message`. */
    data class Refused(val route: String, val code: String?) : SyncException("$route refused")

    data class Malformed(val route: String) : SyncException("$route: unreadable response")
}

/**
 * In-memory chat state and catch-up after every connection open. There is no disk cache: the first [attach] after launch
 * starts from the heads of the chats, later ones catch up from where the device stopped.
 *
 * Runs on the SDK's serial dispatcher, the one of [scope]: no locks, but state may change across every suspension.
 */
internal class SyncEngine(
    private val scope: CoroutineScope, private val clock: Clock, log: (String) -> Unit = {}, private val report: (String) -> Unit = {},
) {
    sealed interface Change {
        /** The conversation list or unread counts. */
        data object Chats : Change

        /** Events joined the end of the chat log: live ones, catch-up or a closed gap. */
        class Events(val chatId: Long, val events: List<UpdateEnvelope>) : Change

        /** A history page joined the start of the log. */
        class Earlier(val chatId: Long, val events: List<UpdateEnvelope>) : Change

        /** The server demanded a full resync: the chat log is empty, the window will load again. */
        data class Reset(val chatId: Long) : Change

        /** An event without pts: typing, delivery and read statuses. Not stored and not caught up. */
        class Ephemeral(val event: UpdateEnvelope) : Change

        /** Outbox: a message was added, sent, refused or found its server copy. */
        data object Outbox : Change

        /** Delivery or read marks of own messages in the chat changed. */
        data class Statuses(val chatId: Long) : Change

        /** The connection turned out to be another person's without `identify` or `logout`: the engine is empty. */
        data object Visitor : Change
    }

    /** @property json the whole preview row: the list screen reads the fields. */
    class ChatPreview(val chatId: Long, val json: JSONObject)

    val changes = Channel<Change>(Channel.UNLIMITED)

    var previews: List<ChatPreview> = emptyList()
        private set
    private val logs = HashMap<Long, ChatTimeline>()
    val timelines: Map<Long, ChatTimeline> get() = logs

    /** Own read pointer: `ptsReadMax` from catch-up and `ptsMax` from `chat.read`. */
    val readPts = HashMap<Long, Long>()

    /** Up to which pts own messages are delivered to and read by the other side. */
    val peerDelivered = HashMap<Long, Long>()
    val peerRead = HashMap<Long, Long>()

    /** Catch-up is done, live events apply immediately. */
    var isSynced = false
        private set
    var ownUserId: Long? = null
        private set

    /** The server has said which conversations the visitor has. */
    var isKnown = false
        private set

    /** Agents by user id: `ONLINE`, `AWAY`, `OFFLINE`. Only those the server has named. */
    val agentStatus = HashMap<Long, String>()

    private val serverUnread = HashMap<Long, Int>()

    /** pts of others' messages that arrived after the `chats.previews` snapshot. */
    private val freshForeign = HashMap<Long, List<Long>>()

    /** Chats with a loaded window: after a reset the window loads again. */
    private val loaded = HashSet<Long>()
    private val needsReload = HashSet<Long>()

    /** Reset chats whose head the server has not named yet. */
    private val orphans = HashSet<Long>()

    private var channel: SyncChannel? = null

    /** Connection number. Work of a previous connection does not touch state after a suspension. */
    private var generation = 0

    /** Grows only when the visitor changes, unlike [generation]: what must survive a drop is checked against it. */
    private var visitor = 0

    /** Not `null` while catch-up runs: live events wait here. */
    private var buffer: ArrayList<UpdateEnvelope>? = null
    private var listener: Job? = null
    private var catchUp: Job? = null
    private val gapTimers = HashMap<Long, Job>()
    private val acked = HashMap<Long, LongRange>()
    private val pendingAcks = HashMap<Long, LongRange>()
    private val ackTimers = HashMap<Long, Job>()
    private val statusQueue = LinkedHashSet<Long>()
    private var statusRunner: Job? = null
    private var lastStatusReply = clock.elapsed() - STATUS_INTERVAL

    /** Outgoing messages in send order. The screen shows them after the log events. */
    var outbox: List<OutgoingMessage> = emptyList()
        private set

    /** App snapshot for the `app` object. */
    var appContext = AppContext()
    val cart = CartSync(scope, log, ::request)
    private var firstChatId: Long? = null
    private val createdChats = HashMap<String, Long>()

    /** An upload and a message may both be the first in a conversation: together they create one chat. */
    private val resolving = Mutex()
    private var pump: Job? = null

    // region Connection

    /** A new connection: subscription, snapshot, catch-up, buffer. */
    fun attach(channel: SyncChannel) {
        detach()
        val generation = generation
        this.channel = channel
        buffer = ArrayList()
        // Subscribe strictly before the snapshot, otherwise the window between them is lost.
        val updates = channel.updates()
        listener = scope.launch { listen(updates, channel, generation) }
        catchUp = scope.launch { runCatchUp(channel, generation) }
    }

    /** The connection is over. Logs remain until the next [attach]. */
    fun detach() {
        generation += 1
        listener?.cancel()
        catchUp?.cancel()
        gapTimers.values.forEach { it.cancel() }
        gapTimers.clear()
        channel = null
        buffer = null
        isSynced = false
        statusRunner?.cancel()
        statusRunner = null
        statusQueue.clear()
    }

    /** The visitor changed (`identify`, `logout`): another's state does not survive the change. */
    fun reset() {
        detach()
        forget()
    }

    private fun forget() {
        visitor += 1
        ackTimers.values.forEach { it.cancel() }
        for (map in listOf(ackTimers, acked, pendingAcks, logs, readPts, serverUnread, freshForeign, peerDelivered, peerRead, createdChats, agentStatus)) map.clear()
        for (set in listOf(loaded, needsReload, orphans)) set.clear()
        previews = emptyList()
        outbox = emptyList()
        firstChatId = null
        ownUserId = null
        isKnown = false
        cart.forget()
        changes.trySend(Change.Chats)
        changes.trySend(Change.Outbox)
    }

    private suspend fun listen(updates: ReceiveChannel<ByteString>, channel: SyncChannel, generation: Int) {
        try {
            updates.consumeEach { data ->
                if (generation != this.generation) return
                // A corrupted envelope is dropped, the stream lives on.
                UpdateEnvelope.parse(data.utf8())?.let { event -> buffer?.add(event) ?: apply(event) } ?: report("updates: unreadable event")
            }
        } catch (_: RSocketException) {
        }
        // The stream was closed by the server ("reconnect and catch up") or the connection ended.
        if (generation != this.generation) return
        detach()
        channel.close()
    }

    // endregion
    // region Catch-up

    private suspend fun runCatchUp(channel: SyncChannel, generation: Int) {
        try {
            // After every SETUP: the function from `identify` may have returned another person's token. Then neither the
            // previous one's conversations nor their unsent messages go to this connection.
            val profile = call("users.profile", JSONObject(), generation)
            val id = profile.optJSONObject("profile")?.whole("userId") ?: throw SyncException.Malformed("users.profile")
            if (ownUserId != null && ownUserId != id) {
                forget()
                changes.trySend(Change.Visitor)
            }
            ownUserId = id
            loadPreviews(generation)

            // A drop: known chats catch up from their cursors.
            if (logs.isNotEmpty()) difference(cursors(), CATCH_UP_LIMIT, generation)
            // Chats without a log: only the head is needed. The `fromPts: 0` cursor is required, the server does not
            // return on its own a chat whose delivery is already acknowledged.
            val unknown = (previews.map { it.chatId } + orphans).filter { it !in logs }.toSortedSet()
            if (unknown.isNotEmpty()) difference(unknown.associateWith { 0L }, 1, generation)
            orphans.clear()
            for (chatId in needsReload.toList()) {
                loadEarlier(chatId)
                needsReload -= chatId
            }

            val (ephemeral, stored) = buffer.orEmpty().partition { (it.pts ?: 0) <= 0 }
            buffer = null
            isSynced = true
            ephemeral.forEach(::apply)
            stored.sortedBy { it.pts }.forEach(::apply)
            changes.trySend(Change.Chats)
            pendingAcks.keys.toList().forEach(::scheduleAck)
            // Delivery and read marks without pts are not caught up: after a drop only the server provides them.
            loaded.forEach(::requestStatuses)
            startPump()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            noteFailure(error)
            // A connection drop closes everything itself; a refusal on a live connection is a reason to open a new one.
            if (generation == this.generation) channel.close()
        }
    }

    private suspend fun loadPreviews(generation: Int) {
        val request = JSONObject().put("limit", 50).put("includeDialogStatus", true).put("includeAssignedAgent", true)
        val rows = call("chats.previews", request, generation).objects("previews")
        rows.forEach(::noteAgent)
        previews = rows.mapNotNull { row -> row.whole("chatId")?.let { ChatPreview(it, row) } }
        // ponytail: the count is taken wholly from the snapshot; a message the server accepted between the snapshot and
        // `sync.getDifference` is not in it until the next catch-up.
        countUnread(rows)
        isKnown = true
    }

    private fun countUnread(rows: List<JSONObject>) {
        serverUnread.clear()
        for (row in rows) serverUnread[row.whole("chatId") ?: continue] = bounded(row.whole("unreadMessagesCount") ?: 0)
        freshForeign.clear()
    }

    private fun noteAgent(row: JSONObject) {
        val agent = row.optJSONObject("assignedAgent") ?: return
        agentStatus[agent.whole("userId") ?: return] = agent.text("status") ?: return
    }

    private fun cursors(): Map<Long, Long> = logs.mapValues { it.value.localPts }

    /** `sync.getDifference` until the server has no more chats. A known chat catches up, a new one is registered by its head. */
    private suspend fun difference(first: Map<Long, Long>, limit: Int, generation: Int) {
        var cursors = first
        // ponytail: 20 pages; a server forever answering `hasMoreChats` will not trap the loop.
        repeat(20) {
            val reply = differencePage(cursors, limit, generation)
            val events = reply.updates().groupBy { it.chatId }
            reply.optJSONArray("resets").items().mapNotNull { it.asWhole() }.forEach(::resetChat)

            for (state in reply.objects("chats")) {
                val chatId = state.whole("chatId") ?: continue
                val head = state.whole("headPts") ?: 0
                state.whole("ptsReadMax")?.let { readPts[chatId] = it } ?: readPts.remove(chatId)
                val from = logs[chatId]?.localPts
                if (from != null && head <= from) continue
                if (from == null || head - from > FAR_BEHIND) {
                    // History is loaded on open; `hasMore` here is no reason to fetch more.
                    if (from != null) resetChat(chatId)
                    logs[chatId] = ChatTimeline(head)
                    orphans -= chatId
                    continue
                }
                var page = events[chatId].orEmpty()
                if (state.flag("hasMore")) {
                    val next = maxOf(state.whole("nextPts") ?: from, from)
                    if (next < head) page = page + fetch(chatId, next, head, generation).first
                }
                // Unread is not counted here: the count has just arrived with the snapshot.
                arrived(logs[chatId]?.cover(from, head, page).orEmpty(), chatId, live = false)
            }
            if (!reply.flag("hasMoreChats")) return
            cursors = cursors()
        }
    }

    private suspend fun differencePage(cursors: Map<Long, Long>, limit: Int, generation: Int): JSONObject {
        fun body(limit: Int) = JSONObject().put("limitPerChat", limit).put(
            "chats",
            JSONArray(cursors.toSortedMap().map { (chatId, pts) -> JSONObject().put("chatId", chatId).put("fromPts", pts) }),
        )
        return try {
            call("sync.getDifference", body(limit), generation)
        } catch (error: RSocketException.ResponseTooLarge) {
            if (limit <= SMALL_LIMIT) throw error
            call("sync.getDifference", body(SMALL_LIMIT), generation)
        }
    }

    private fun resetChat(chatId: Long) {
        if (logs.remove(chatId) == null) return
        acked -= chatId
        pendingAcks -= chatId
        if (loaded.remove(chatId)) needsReload += chatId
        orphans += chatId
        changes.trySend(Change.Reset(chatId))
    }

    // endregion
    // region Events

    private fun apply(event: UpdateEnvelope) {
        val chatId = event.chatId
        // Events without a log: on the wire they have no pts or it is 0.
        if (chatId == null || event.pts == null || event.pts <= 0) {
            if (event.type == "USER_STATUS_CHANGED") {
                val user = event.event.whole("userId")
                val status = event.event.text("status") ?: (event.event.opt("isOnline") as? Boolean)?.let { if (it) "ONLINE" else "OFFLINE" }
                if (user != null && status != null) agentStatus[user] = status
            }
            if (chatId != null && (event.type == "MESSAGE_DELIVERED" || event.type == "MESSAGE_READ")) {
                val range = event.event.optJSONObject("range")
                val to = range?.whole("to")
                if (to != null && range.whole("senderId") != ownUserId) raise(chatId, to, if (event.type == "MESSAGE_READ") to else null)
            }
            changes.trySend(Change.Ephemeral(event))
            return
        }
        if (chatId !in logs) {
            // The chat appeared after the snapshot. History below the event loads on request, the list row comes from
            // the server.
            logs[chatId] = ChatTimeline(event.pts - 1)
            refreshPreviews()
        }
        arrived(logs[chatId]?.apply(event).orEmpty(), chatId, live = true)
        if (logs[chatId]?.gap != null) scheduleGapFill(chatId)
        // The event names the new assignee but not their status.
        if (event.type in ASSIGNMENTS) quietly { generation ->
            val request = JSONObject().put("limit", 50).put("includeAssignedAgent", true)
            call("chats.previews", request, generation).objects("previews").forEach(::noteAgent)
        }
    }

    /** Events joined the log in sequence. */
    private fun arrived(events: List<UpdateEnvelope>, chatId: Long, live: Boolean) {
        if (events.isEmpty()) return
        settle(events, chatId)
        changes.trySend(Change.Events(chatId, events))
        val foreign = if (live) events.filter(::isForeignMessage).mapNotNull { it.pts } else emptyList()
        if (foreign.isNotEmpty()) {
            freshForeign[chatId] = freshForeign[chatId].orEmpty() + foreign
            changes.trySend(Change.Chats)
        }
        acknowledge(chatId, events)
    }

    fun refreshPreviews() = quietly(::loadPreviews)

    /** A request nobody waits for: after a failure the next catch-up brings the same. */
    private fun quietly(work: suspend (generation: Int) -> Unit) {
        val generation = generation
        scope.launch {
            try {
                work(generation)
                changes.trySend(Change.Chats)
            } catch (_: RSocketException) {
            } catch (_: SyncException) {
            }
        }
    }

    private fun scheduleGapFill(chatId: Long) {
        if (chatId in gapTimers) return
        val generation = generation
        gapTimers[chatId] = scope.launch {
            // Delivery order is not guaranteed: the neighbor usually arrives on its own.
            delay(GAP_DELAY)
            gapTimers -= chatId
            val (from, to) = logs[chatId]?.gap ?: return@launch
            val page = try {
                fetch(chatId, from, to, generation).first
            } catch (_: RSocketException) {
                return@launch // harmless: catch-up after reconnecting closes the gap
            } catch (_: SyncException) {
                return@launch
            }
            arrived(logs[chatId]?.cover(from, to, page).orEmpty(), chatId, live = true)
            if (logs[chatId]?.gap != null) scheduleGapFill(chatId)
        }
    }

    // endregion
    // region History

    /** A history page below what is loaded. The first call opens the chat with the window `(headPts - 50, headPts]`. */
    suspend fun loadEarlier(chatId: Long) {
        val timeline = logs[chatId]
        if (timeline == null || timeline.historyExhausted) return
        val to = timeline.lowerPts
        val from = maxOf(to - WINDOW, 0)
        val (events, minAvailable) = fetch(chatId, from, to, generation)
        // While the request was in flight, the chat was reset or a parallel call already loaded the page.
        val current = logs[chatId]?.takeIf { it.lowerPts == to } ?: return
        val added = current.prepend(from, events, minAvailable)
        loaded += chatId
        settle(added, chatId)
        changes.trySend(Change.Earlier(chatId, added))
        acknowledge(chatId, added)
        requestStatuses(chatId)
    }

    /** `chat.updates.get` over the whole range `(from, to]`, and `minAvailablePts`. `limit` cuts the page, the rest is fetched. */
    private suspend fun fetch(chatId: Long, from: Long, to: Long, generation: Int): Pair<List<UpdateEnvelope>, Long?> {
        val events = ArrayList<UpdateEnvelope>()
        var cursor = from
        var minAvailable: Long? = null
        // No honest range is longer than `FAR_BEHIND`, a handful of pages: a server that keeps answering `hasMore` does
        // not get an endless loop.
        for (page in 0 until 50) {
            if (cursor >= to) break
            val request = JSONObject().put("chatId", chatId).put("fromPts", cursor).put("toPts", to).put("limit", 200)
            val reply = call("chat.updates.get", request, generation)
            events += reply.updates()
            minAvailable = reply.whole("minAvailablePts")
            val next = reply.whole("nextPts")
            if (!reply.flag("hasMore") || next == null || next <= cursor) break
            cursor = next
        }
        return events to minAvailable
    }

    // endregion
    // region Delivery and read

    /** The events were received by the device. Acknowledgements of a chat accumulate and go in one call. */
    private fun acknowledge(chatId: Long, events: List<UpdateEnvelope>) {
        val range = (events.firstOrNull()?.pts ?: return)..(events.last().pts ?: return)
        if (range in acked[chatId]) return
        acked[chatId] = hull(acked[chatId], range)
        pendingAcks[chatId] = hull(pendingAcks[chatId], range)
        scheduleAck(chatId)
    }

    private fun scheduleAck(chatId: Long) {
        if (chatId in ackTimers) return
        ackTimers[chatId] = scope.launch {
            delay(ACK_DELAY)
            ackTimers -= chatId
            flushAck(chatId)
        }
    }

    private suspend fun flushAck(chatId: Long) {
        val (started, connection) = visitor to generation
        // Without a connection the range waits for the next catch-up.
        val channel = channel
        if (channel == null || !isSynced) return
        val range = pendingAcks.remove(chatId) ?: return
        try {
            // `success: false` (`beyond chat head`) is a client error: must not be retried, so the answer is not read.
            channel.request("chat.updates.delivered", JSONObject().put("chatId", chatId).put("ptsMin", range.first).put("ptsMax", range.last).encoded())
        } catch (_: RSocketException.Remote) {
            // A server refusal on a live connection is not fixed by retrying.
        } catch (_: RSocketException) {
            // Drop: retry is safe. Not after a visitor change: the range would go out on the next visitor's socket. Nor
            // after the server reset the chat: `acked` no longer covers the range then.
            if (started != visitor || range !in acked[chatId]) return
            pendingAcks[chatId] = hull(pendingAcks[chatId], range)
            // The next connection has already caught up: its catch-up did not see this range.
            if (connection != generation && isSynced) scheduleAck(chatId)
        }
    }

    /**
     * A range of shown messages was read. The response carries no state, so the count is reduced by others' messages in
     * the log that the range covered; if the log has none from others above the range, no unread remain at all. The next
     * catch-up reconciles the count with the server.
     */
    suspend fun markRead(chatId: Long, range: LongRange) {
        call("chat.read", JSONObject().put("chatId", chatId).put("ptsMin", range.first).put("ptsMax", range.last), generation)
        val old = readPts[chatId] ?: 0
        if (range.last <= old) return
        readPts[chatId] = range.last
        val before = unreadCount(chatId)
        val foreign = logs[chatId]?.events.orEmpty().filter(::isForeignMessage).mapNotNull { it.pts }
        val fresh = freshForeign[chatId].orEmpty()
        serverUnread[chatId] = if (foreign.any { it > range.last }) {
            maxOf(0, (serverUnread[chatId] ?: 0) - foreign.count { it > old && it <= range.last && it !in fresh })
        } else {
            0
        }
        freshForeign[chatId] = fresh.filter { it > range.last }
        if (unreadCount(chatId) != before) changes.trySend(Change.Chats)
    }

    /**
     * Everything is read: for a count behind which the loaded feed has no messages at all. State is taken from the
     * response: pts is not invented locally.
     */
    suspend fun markRead(chatId: Long) {
        val ptsMax = call("chat.read", JSONObject().put("chatId", chatId).put("readToLatest", true), generation).whole("ptsMax")
        if (ptsMax != null) readPts[chatId] = ptsMax
        val before = unreadCount(chatId)
        serverUnread[chatId] = 0
        // A message that overtook the response stays unread.
        freshForeign[chatId] = freshForeign[chatId].orEmpty().filter { ptsMax != null && it > ptsMax }
        if (unreadCount(chatId) != before) changes.trySend(Change.Chats)
    }

    /** The server count plus new messages from others. Not a pts difference: pts counts non-messages too. */
    fun unreadCount(chatId: Long): Int = (serverUnread[chatId] ?: 0) + (freshForeign[chatId]?.size ?: 0)

    val totalUnread: Int get() = (serverUnread.keys + freshForeign.keys).sumOf(::unreadCount)

    /**
     * The count of a conversation from a notification. With a live connection the count follows the events, and a late
     * notification does not touch it.
     */
    fun noteUnread(chatId: Long, count: Int) {
        if (channel != null || unreadCount(chatId) == bounded(count.toLong())) return
        serverUnread[chatId] = bounded(count.toLong())
        freshForeign.remove(chatId)
        changes.trySend(Change.Chats)
    }

    /**
     * `chats.previews` asked for with the chat closed: the counts are replaced by the server's.
     *
     * @return how many conversations there are; `null`: refused, or the chat has been opened and provides the counts.
     */
    fun reconcile(reply: JSONObject): Int? {
        if (channel != null || reply.opt("success") == false) return null
        countUnread(reply.objects("previews"))
        changes.trySend(Change.Chats)
        return serverUnread.size
    }

    // endregion
    // region Statuses of own messages

    private fun raise(chatId: Long, delivered: Long?, read: Long?) {
        val before = peerDelivered[chatId] to peerRead[chatId]
        if (read != null) peerRead[chatId] = maxOf(peerRead[chatId] ?: 0, read)
        // What is read is delivered.
        listOfNotNull(delivered, read).maxOrNull()?.let { peerDelivered[chatId] = maxOf(peerDelivered[chatId] ?: 0, it) }
        if (before != peerDelivered[chatId] to peerRead[chatId]) changes.trySend(Change.Statuses(chatId))
    }

    /** Ask the server about the open chat if its window has own messages not marked as read. */
    private fun requestStatuses(chatId: Long) {
        val read = peerRead[chatId] ?: 0
        val unsettled = logs[chatId]?.events.orEmpty().any { (it.pts ?: 0) > read && it.type == NEW_MESSAGE && !isForeignMessage(it) }
        if (!isSynced || !unsettled) return
        statusQueue += chatId
        if (statusRunner != null) return
        val generation = generation
        // Calls go one at a time: that keeps the pause between them that the server requires.
        statusRunner = scope.launch {
            while (generation == this@SyncEngine.generation) {
                val next = statusQueue.firstOrNull() ?: break
                statusQueue -= next
                loadStatuses(next, generation)
            }
            if (generation == this@SyncEngine.generation) statusRunner = null
        }
    }

    private suspend fun loadStatuses(chatId: Long, generation: Int) {
        var after = maxOf(logs[chatId]?.lowerPts ?: return, peerRead[chatId] ?: 0)
        // ponytail: 5 pages of 200 own messages; a longer window stays without marks until the next catch-up.
        repeat(5) {
            delay(lastStatusReply + STATUS_INTERVAL - clock.elapsed())
            val reply = try {
                call("chat.statuses.get", JSONObject().put("chatId", chatId).put("afterPts", after).put("limit", 200), generation)
            } catch (_: RSocketException) {
                return
            } catch (_: SyncException) {
                return // a refusal is not retried: marks arrive as live events or after the next catch-up
            } finally {
                lastStatusReply = clock.elapsed()
            }
            val statuses = reply.objects("statuses")
            fun top(flag: String) = statuses.filter { it.flag(flag) }.mapNotNull { it.whole("pts") }.maxOrNull()
            raise(chatId, top("isDelivered"), top("isRead"))
            val last = statuses.mapNotNull { it.whole("pts") }.maxOrNull()
            if (!reply.flag("hasMore") || last == null || last <= after) return
            after = last
        }
    }

    fun isForeignMessage(event: UpdateEnvelope): Boolean {
        val sender = event.event.whole("senderId")
        return event.type == NEW_MESSAGE && sender != null && sender != ownUserId
    }

    // endregion
    // region Sending

    /**
     * The message is queued and sent in order; without a connection it waits for one. Returns its id, `null` if the text
     * is empty (and there is no file) or too long: the composer does not allow that.
     */
    fun send(text: String, destination: Destination, replyTo: Long? = null, mediaId: Long? = null, proactive: ProactiveSend? = null): String? {
        val trimmed = text.trim()
        if ((trimmed.isEmpty() && mediaId == null) || trimmed.length > MAX_TEXT) return null
        val draft = OutgoingMessage(
            UUID.randomUUID().toString(), destination, (destination as? Destination.Chat)?.id, trimmed, clock.now(), replyTo = replyTo, mediaId = mediaId,
            proactive = proactive,
        )
        outbox = outbox + draft
        changes.trySend(Change.Outbox)
        startPump()
        return draft.id
    }

    /** "Retry" on an unsent message. Same `clientMessageId`. */
    fun retry(id: String) {
        update(id) { if (it.state is OutgoingMessage.State.Failed) it.copy(state = OutgoingMessage.State.Sending, queuedAt = clock.now()) else it }
        startPump()
    }

    /** Remove the unsent one. */
    fun discard(id: String) = drop { it.id == id && it.state is OutgoingMessage.State.Failed }

    private fun startPump() {
        if (pump != null || !isSynced) return
        pump = scope.launch {
            try {
                runPump()
            } finally {
                pump = null
            }
        }
    }

    /** One message at a time: the order on the server matches the one on screen. */
    private suspend fun runPump() {
        while (true) {
            val draft = outbox.firstOrNull { it.state == OutgoingMessage.State.Sending } ?: return
            if (clock.now() - draft.queuedAt >= IDEMPOTENCY_WINDOW) {
                // The server may have forgotten `clientMessageId`: a silent retry would risk a duplicate.
                fail(draft, OutgoingMessage.Failure.Expired)
                continue
            }
            val connection = generation
            if (attempt(draft, connection)) continue
            // Not delivered. On the same connection, retry after a pause; without one the next catch-up picks up the queue.
            if (!isSynced) return
            if (connection == generation) delay(RESEND_DELAY)
            if (!isSynced) return
        }
    }

    /** `true`: the message's fate is decided, accepted or refused. `false`: no response, retry. */
    private suspend fun attempt(draft: OutgoingMessage, generation: Int): Boolean {
        try {
            val chatId = resolve(draft.destination, generation)
            // The draft moves to the real chat in one step and before sending.
            update(draft.id) { it.copy(chatId = chatId) }
            val request = JSONObject().put("chatId", chatId).put("text", draft.text.ifEmpty { JSONObject.NULL }).put("clientMessageId", draft.id)
                .put("replyToMessageId", draft.replyTo).put("mediaId", draft.mediaId).put("app", appContext.encoded())
            for ((key, value) in draft.proactive?.fields.orEmpty()) request.put(key, value)
            val pointer = cart.binding.pointer
            request.put("shopifyCart", pointer?.encoded())
            val reply = call("chat.send", request, generation)
            val pts = reply.whole("pts") ?: 0
            val isAccepted = reply.text("status") != "FAILED" && pts > 0
            // Whatever the server says about the cart, the message is sent.
            if (isAccepted) reply.whole("messageId")?.let { cart.binding.sent(chatId, it, pointer, CartBinding.Answer.from(reply.optJSONObject("shopifyCart"))) }
            when {
                // `status: FAILED` arrives with `messageId: 0`, `pts: 0` and no reason.
                !isAccepted -> fail(draft, OutgoingMessage.Failure.Refused(null))
                // Own event arrived before the response.
                (logs[chatId]?.localPts ?: 0) >= pts -> drop { it.id == draft.id }
                else -> update(draft.id) { it.copy(state = OutgoingMessage.State.Sent(pts)) }
            }
        } catch (refused: SyncException.Refused) {
            fail(draft, if (refused.code == "OPEN_DIALOGS_LIMIT_REACHED") OutgoingMessage.Failure.ConversationLimit else OutgoingMessage.Failure.Refused(refused.code))
        } catch (_: SyncException.Malformed) {
            fail(draft, OutgoingMessage.Failure.Refused(null))
        } catch (remote: RSocketException.Remote) {
            val gateway = remote.error.gateway
            if (gateway?.retryable == true) return false
            fail(draft, OutgoingMessage.Failure.Refused(gateway?.code))
        } catch (_: RSocketException) {
            return false // drop or timeout: retrying with the same `clientMessageId` is safe
        } catch (_: SyncException.Offline) {
            return false
        }
        return true
    }

    /** The chat is not created in advance, otherwise an empty conversation appears in the inbox: only with the first message. */
    private suspend fun resolve(destination: Destination, generation: Int): Long = resolving.withLock {
        suspend fun created(route: String, body: JSONObject): Long =
            call(route, body, generation).whole("chatId") ?: throw SyncException.Malformed(route)
        when (destination) {
            is Destination.Chat -> destination.id
            Destination.First -> firstChatId ?: created("chat.start", JSONObject()).also { firstChatId = it }
            // ponytail: `chats.create` has no idempotency key; a retry after a lost response creates a second empty
            // conversation. Fixed with a key on the backend, not here.
            is Destination.New -> createdChats[destination.key]
                ?: created("chats.create", JSONObject().put("type", "USER")).also { createdChats[destination.key] = it }
        }
    }

    /** Own server copy joined the log: the draft is no longer needed. */
    private fun settle(events: List<UpdateEnvelope>, chatId: Long) {
        if (outbox.isEmpty()) return
        // Only the sender's copy of the event carries `clientMessageId`: it may overtake the `chat.send` response.
        val ids = events.filter { it.type == NEW_MESSAGE }.mapNotNullTo(HashSet()) { it.event.text("clientMessageId") }
        val pts = events.mapNotNullTo(HashSet()) { it.pts }
        drop { it.id in ids || (it.chatId == chatId && (it.state as? OutgoingMessage.State.Sent)?.pts in pts) }
    }

    private fun fail(draft: OutgoingMessage, why: OutgoingMessage.Failure) = update(draft.id) { it.copy(state = OutgoingMessage.State.Failed(why)) }

    private fun update(id: String, change: (OutgoingMessage) -> OutgoingMessage) = replaceOutbox(outbox.map { if (it.id == id) change(it) else it })

    private fun drop(which: (OutgoingMessage) -> Boolean) = replaceOutbox(outbox.filterNot(which))

    private fun replaceOutbox(new: List<OutgoingMessage>) {
        if (new == outbox) return
        outbox = new
        changes.trySend(Change.Outbox)
    }

    // endregion
    // region Requests

    /** The chat behind the destination; creates it if there is none yet. */
    suspend fun chatId(destination: Destination): Long = resolve(destination, ready())

    /** The same without creating it. */
    fun knownChat(destination: Destination): Long? = when (destination) {
        is Destination.Chat -> destination.id
        Destination.First -> firstChatId
        is Destination.New -> createdChats[destination.key]
    }

    /** A request of the screen. */
    suspend fun request(route: String, body: JSONObject): JSONObject = call(route, body, ready())

    fun signal(route: String, body: JSONObject) {
        if (isSynced) channel?.signal(route, body.encoded())
    }

    /** Before the catch-up is over it is not known whose connection this is. */
    private fun ready(): Int = if (isSynced) generation else throw SyncException.Offline

    private suspend fun call(route: String, body: JSONObject, generation: Int): JSONObject {
        val channel = channel
        if (channel == null || generation != this.generation) throw SyncException.Offline
        val data = try {
            channel.request(route, body.encoded())
        } catch (error: RSocketException.Remote) {
            val refusal = error.error.gateway
            if (refusal?.retryable != true && refusal?.code != "GATEWAY_AUTH_TOKEN_INVALID") report("$route: refused, ${refusal?.code.loggedCode}")
            throw error
        }
        if (generation != this.generation) throw SyncException.Offline
        val reply = parseObject(data.utf8()) ?: throw SyncException.Malformed(route).also(::noteFailure)
        if (reply.opt("success") == false) {
            throw SyncException.Refused(route, listOf("errorCode", "code", "message").firstNotNullOfOrNull { reply.text(it) })
        }
        return reply
    }

    /** A refusal in the answer itself is left to whoever asked: most of them are ordinary. */
    private fun noteFailure(error: Exception) {
        if (error is SyncException.Malformed) report("${error.route}: unreadable response")
    }

    /** Response events in stream envelopes. A corrupted envelope is skipped, as in the stream. */
    private fun JSONObject.updates(): List<UpdateEnvelope> = objects("updates").mapNotNull(UpdateEnvelope::from)

    // endregion

    companion object {
        /** History window in pts. pts counts all events, so the window may hold fewer messages. */
        const val WINDOW = 50L
        const val CATCH_UP_LIMIT = 50

        /** After a response over the size limit. */
        const val SMALL_LIMIT = 5

        /** A lag at which catching up page by page costs more than starting the chat from the head. */
        const val FAR_BEHIND = 1000L
        const val GAP_DELAY = 1_000L
        const val ACK_DELAY = 1_500L

        /** The server counts length in UTF-16 units. */
        const val MAX_TEXT = 4096

        /** The server remembers `clientMessageId` for at least 60 minutes; the margin covers the device clock and transit. */
        const val IDEMPOTENCY_WINDOW = 50 * 60_000L
        const val RESEND_DELAY = 5_000L

        /** The server accepts `chat.statuses.get` no more than once per 500 ms per user. */
        const val STATUS_INTERVAL = 500L
        private const val NEW_MESSAGE = "NEW_MESSAGE"
        private val ASSIGNMENTS = setOf("DISCUSSION_ASSIGNED", "DISCUSSION_REASSIGNED", "DISCUSSION_HANDOFF", "DISCUSSION_AI_RESUMED")

        /** So that the sum over chats cannot overflow. */
        private fun bounded(count: Long): Int = count.coerceIn(0, 99_999).toInt()

        private fun hull(a: LongRange?, b: LongRange): LongRange = if (a == null) b else minOf(a.first, b.first)..maxOf(a.last, b.last)

        private operator fun LongRange?.contains(inner: LongRange): Boolean = this != null && first <= inner.first && inner.last <= last
    }
}
