package ai.trusend.sdk.rsocket

import ai.trusend.sdk.Clock
import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.auth.AuthRefusal
import ai.trusend.sdk.auth.JwtClaims
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject

/**
 * Keeps the connection while it is needed: opens it, reconnects after a drop, renews the token.
 * Runs on the SDK's serial dispatcher, the one of [scope].
 */
internal class ConnectionSupervisor(
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val token: suspend (fresh: Boolean) -> String,
    private val makeTransport: () -> Transport,
) {
    sealed interface Status {
        /** No connection needed: the chat is not on screen. */
        data object Idle : Status

        /** Requesting a token or opening the socket. */
        data object Connecting : Status

        /** The handshake is over, SETUP sent. The protocol has no SETUP acknowledgement: success shows in the first response. */
        data object Open : Status

        /** Pause before a retry. */
        data object Waiting : Status

        /** Out of attempts. Next comes the [retry] signal: the chat is back on screen, network, a new send. */
        data object Exhausted : Status

        /** Authorization refusal: no retry. */
        data class Refused(val reason: AuthRefusal.Reason) : Status

        val isStuck: Boolean get() = this is Refused || this == Exhausted || this == Waiting
    }

    sealed interface Event {
        data class StatusChanged(val status: Status) : Event

        /**
         * A new connection. The receiver immediately subscribes to `updates` and catches up: requests queue until the
         * handshake is over.
         */
        class Opened(val connection: RSocketConnection) : Event
    }

    val events = Channel<Event>(Channel.UNLIMITED)

    var status: Status = Status.Idle
        private set

    private var wanted = false
    private var runner: Job? = null
    private var needsFreshToken = false
    var connection: RSocketConnection? = null
        private set

    fun open() {
        if (wanted) return
        wanted = true
        restart()
    }

    /** Closing it ourselves does not trigger a reconnect. */
    fun close() {
        wanted = false
        runner?.cancel()
        runner = null
        val closing = connection
        connection = null
        set(Status.Idle)
        closing?.close()
    }

    /** A "try now" signal. */
    fun retry() {
        if (!wanted || connection != null || status == Status.Connecting) return
        restart()
    }

    private fun restart() {
        runner?.cancel()
        runner = scope.launch { run() }
    }

    private suspend fun run() {
        var attempt = 0

        /** Retry after 1, 2, 4… s, no more than 30 s, ±25% jitter. `false`: out of attempts. */
        suspend fun pause(atLeast: Long = 0): Boolean {
            attempt += 1
            if (attempt > MAX_ATTEMPTS) {
                set(Status.Exhausted)
                return false
            }
            set(Status.Waiting)
            delay(maxOf((backoff(attempt) * Random.nextDouble(0.75, 1.25)).toLong(), atLeast))
            return true
        }

        while (true) {
            set(Status.Connecting)
            val token = try {
                token(needsFreshToken)
            } catch (error: Exception) {
                // `close()` interrupted the wait: the status is no longer this loop's to set.
                currentCoroutineContext().ensureActive()
                if (error is AuthRefusal) return set(Status.Refused(error.reason))
                if (pause(atLeast = ((error as? ApiException.RateLimited)?.retryAfter ?: 0) * 1000)) continue else return
            }
            currentCoroutineContext().ensureActive()
            needsFreshToken = false

            val transport = makeTransport()
            val opened = RSocketConnection(transport, token, scope, clock.elapsed)
            connection = opened
            opened.start()
            val openedAt = clock.elapsed()
            events.trySend(Event.Opened(opened))
            val handshake = scope.launch {
                transport.awaitOpen()
                if (connection === opened) set(Status.Open)
            }
            val renewal = scope.launch { renew(opened, token) }
            val end = try {
                opened.awaitEnd()
            } finally {
                handshake.cancel()
                renewal.cancel()
            }

            connection = null
            if (clock.elapsed() - openedAt >= STABLE_AFTER) attempt = 0
            val refusal = (end as? RSocketException.Rejected)?.error?.gateway
            if (refusal?.code == "GATEWAY_AUTH_TOKEN_INVALID") needsFreshToken = true
            if (refusal?.code == "GATEWAY_ACCESS_DENIED" && !refusal.retryable) return set(Status.Refused(AuthRefusal.Reason.UNAVAILABLE))
            if (!pause()) return
        }
    }

    private suspend fun renew(connection: RSocketConnection, initial: String) {
        var current = initial
        while (true) {
            val at = JwtClaims.parse(current)?.renewalAt(clock.now()) ?: return
            // No more than once per 30 s: the app may return the same old token from `identify`.
            delay(maxOf(at - clock.now(), 30_000))
            val fresh = try {
                token(true)
            } catch (_: AuthRefusal) {
                return // access revoked: the server closes the connection itself, the loop gets a refusal
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                continue // a failed token request does not disable renewal
            }
            currentCoroutineContext().ensureActive()
            // A different visitor on a live socket is not allowed: only a new connection. The fresh token is already in
            // memory, no new request needed.
            if (JwtClaims.parse(fresh)?.subject != JwtClaims.parse(current)?.subject) return connection.close()
            try {
                connection.request("session.reauth", JSONObject.quote(fresh).encodeUtf8())
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return connection.close() // renewal refused: reopen
            }
            current = fresh
        }
    }

    private fun set(new: Status) {
        if (status == new) return
        status = new
        events.trySend(Event.StatusChanged(new))
    }

    companion object {
        const val MAX_ATTEMPTS = 10

        /** A connection that lived this long counts as successful, the attempt count restarts. */
        const val STABLE_AFTER = 30_000L

        fun backoff(attempt: Int): Long = minOf(30_000L, 1000L shl minOf(attempt - 1, 5))
    }
}
