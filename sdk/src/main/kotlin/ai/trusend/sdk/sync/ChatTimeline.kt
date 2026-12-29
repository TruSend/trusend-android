package ai.trusend.sdk.sync

import ai.trusend.sdk.UpdateEnvelope
import java.util.TreeMap

/**
 * In-memory log of one chat: the covered pts range and the events in it.
 *
 * The covered range is `(lowerPts, localPts]`. Below [lowerPts] is history, loaded on request. Above [localPts] events
 * wait until their neighbors arrive: delivery order is not guaranteed.
 *
 * @param headPts the chat is known by its head, from `sync.getDifference`. No events yet.
 */
internal class ChatTimeline(headPts: Long) {
    /** Lower bound of the covered range, not included in it. */
    var lowerPts = headPts
        private set

    /** Events up to this pts are applied without gaps. */
    var localPts = headPts
        private set

    /** Nothing more to load above. */
    var historyExhausted = headPts == 0L
        private set

    private val log = ArrayList<UpdateEnvelope>()
    private val ahead = TreeMap<Long, UpdateEnvelope>()

    /** Events of the covered range in ascending pts. `SKIPPED` is here too: pts advances, nothing to show. */
    val events: List<UpdateEnvelope> get() = log

    /** Internal gap `(from, to]`: an event ahead has arrived, but its neighbors before it have not. */
    val gap: Pair<Long, Long>? get() = if (ahead.isEmpty()) null else localPts to ahead.firstKey() - 1

    /**
     * A live event. Returns the events that joined the log in sequence: the event itself and those waiting for it.
     * A duplicate and an event without pts yield nothing.
     */
    fun apply(event: UpdateEnvelope): List<UpdateEnvelope> {
        val pts = event.pts
        if (pts == null || pts <= localPts) return emptyList()
        ahead[pts] = event
        return drain()
    }

    /**
     * The server's answer for the range `(from, to]`: catch-up or closing a gap. The range counts as covered even if
     * the answer lacks some pts: the server answered honestly, no need to repeat.
     */
    fun cover(from: Long, to: Long, page: List<UpdateEnvelope>): List<UpdateEnvelope> {
        for (event in page) if (event.pts != null && event.pts > localPts) ahead[event.pts] = event
        // The answer starts above the known part: a gap remains between `localPts` and `from`, the next request closes it.
        if (from > localPts || to <= localPts) return drain()
        val covered = ahead.headMap(to, true)
        val applied = covered.values.toList()
        covered.clear()
        log += applied
        localPts = to
        return applied + drain()
    }

    /** A history page `(from, lowerPts]`. Returns the added events in ascending pts. */
    fun prepend(from: Long, page: List<UpdateEnvelope>, minAvailablePts: Long?): List<UpdateEnvelope> {
        if (from >= lowerPts) return emptyList()
        val older = page.filter { it.pts != null && it.pts > from && it.pts <= lowerPts }.sortedBy { it.pts }
        log.addAll(0, older)
        lowerPts = from
        historyExhausted = from <= (minAvailablePts ?: 0)
        return older
    }

    private fun drain(): List<UpdateEnvelope> {
        val applied = ArrayList<UpdateEnvelope>()
        while (true) {
            applied += ahead.remove(localPts + 1) ?: break
            localPts += 1
        }
        log += applied
        return applied
    }
}
