package ai.trusend.sdk.triggers

import ai.trusend.sdk.Clock
import ai.trusend.sdk.Log
import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.api.PublicApi
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Triggers of the organization: asking for them, what the rules need to know, counting what was shown and telling the
 * server about it.
 *
 * Nothing at all without consent to storage: the count of what was shown is a record of the visitor's behavior, and
 * without it "once" and "the first visit" would come back on every launch.
 *
 * Main thread only.
 *
 * @param consent whether it is given right now.
 * @param store [stored] has changed.
 * @param loaded triggers have arrived: the open chat tries to show one.
 */
internal class TriggerEngine(
    private val appId: String,
    private val api: PublicApi,
    private val log: Log,
    private val clock: Clock,
    private val device: () -> Device,
    private val scope: CoroutineScope,
    private val serial: CoroutineDispatcher,
    private val consent: () -> Boolean,
    private val store: () -> Unit,
    private val loaded: () -> Unit,
) {
    private var triggers: Triggers? = null
    private var loadedAt: Long? = null
    private var isLoading = false
    val isLoaded: Boolean get() = triggers != null

    /** The server lets the response live for five minutes. */
    fun load() {
        if (isLoading || !consent() || loadedAt.let { it != null && clock.elapsed() - it < FRESH }) return
        isLoading = true
        scope.launch {
            try {
                val fresh = withContext(serial) { api.triggers(appId) }
                triggers = fresh
                loadedAt = clock.elapsed()
                val foreign = fresh.list.mapNotNull { trigger -> TriggerRules.inapplicable(trigger)?.let { "${trigger.id}: $it" } }
                log.debug("triggers: ${fresh.list.size}, unreadable: ${fresh.dropped}, not for apps: ${foreign.joinToString("; ").ifEmpty { "none" }}")
                loaded()
            } catch (error: ApiException) {
                log.error("triggers not loaded: ${error.logged}")
            } finally {
                isLoading = false
            }
        }
    }

    // region The launch and the visitor

    private var ledger = TriggerLedger(TriggerLedger.Visitor(launches = 0))
    private var isIdentified = false

    /** One launch of the app for one visitor. */
    private var sessionId = UUID.randomUUID().toString()

    private var timeOnScreen = 0L
    private var onScreenSince: Long? = null

    /** What is on disk has been read, or there is nothing to expect from it any more. */
    private var isRestored = false
    private var isCounted = false

    val stored: String get() = ledger.visitor.stored

    fun restore(stored: String?) {
        if (isRestored) return
        isRestored = true
        TriggerLedger.Visitor.from(stored)?.let { ledger.visitor = it }
        countLaunch()
    }

    fun setForeground(isOnScreen: Boolean) {
        val since = onScreenSince
        if (isOnScreen) {
            onScreenSince = since ?: clock.elapsed()
            countLaunch()
        } else if (since != null) {
            timeOnScreen += clock.elapsed() - since
            onScreenSince = null
        }
    }

    /** Android also starts an app for work in the background: that is not a visit. */
    private fun countLaunch() {
        if (isCounted || !isRestored || onScreenSince == null) return
        isCounted = true
        ledger.visitor = ledger.visitor.copy(launches = ledger.visitor.launches + 1)
        store()
    }

    /**
     * Nothing of the previous visitor's launch passes to the next one.
     *
     * @param forget after a logout it is a new person; signing in keeps the record: it is the same one.
     */
    fun visitorChanged(isIdentified: Boolean = this.isIdentified, forget: Boolean = false) {
        this.isIdentified = isIdentified
        sessionId = UUID.randomUUID().toString()
        if (forget) isRestored = true
        ledger = TriggerLedger(if (forget) TriggerLedger.Visitor(launches = if (isCounted) 1 else 0) else ledger.visitor)
        store()
        countLaunch()
    }

    fun visitorWrote() {
        if (ledger.visitor.chatted) return
        ledger.visitor = ledger.visitor.copy(chatted = true)
        store()
    }

    // endregion
    // region Showing

    /** For a chat the visitor has just opened. Nothing is counted yet: [shown] does that. */
    fun choose(chatIsEmpty: Boolean, chatIsActive: Boolean, teamIsAvailable: Boolean?): TriggerRules.Choice? {
        val triggers = triggers.takeIf { consent() } ?: return null
        val timeInApp = timeOnScreen + (onScreenSince?.let { clock.elapsed() - it } ?: 0)
        return TriggerRules.pick(triggers, ledger, TriggerRules.Signals(clock.now(), timeInApp, teamIsAvailable, isIdentified, device(), chatIsEmpty, chatIsActive))
    }

    /** @return what the first reply carries, `null` if the message does not ask for it. */
    fun shown(choice: TriggerRules.Choice): ProactiveSend? {
        val all = listOf(choice.nudge) + choice.actions
        for (trigger in all) ledger.record(trigger, clock.now())
        store()
        // The chat was opened by the visitor and is on screen: what is shown is seen at once.
        report(all.map { it.id to "FIRED" } + (choice.nudge.id to "SEEN"))
        log.info("trigger ${choice.nudge.id} shown, actions: ${choice.actions.size}")
        if ((choice.nudge.action as? Trigger.Action.Message)?.carriesContext != true) return null
        return ProactiveSend(choice.nudge.id, choice.actions.map { it.id }, appId, sessionId)
    }

    /** The visitor answered the message or the form. */
    fun engaged(triggerId: Long) = report(listOf(triggerId to "ENGAGED"))

    /** One after another: the server gets them in the order they happened. */
    private fun report(events: List<Pair<Long, String>>) {
        if (!consent()) return
        val (session, type) = sessionId to device().type
        scope.launch { withContext(serial) { for ((id, event) in events) api.triggerEvent(appId, id, session, event, type) } }
    }

    // endregion

    private companion object {
        const val FRESH = 300_000L
    }
}
