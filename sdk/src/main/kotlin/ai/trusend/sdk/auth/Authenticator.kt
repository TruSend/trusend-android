package ai.trusend.sdk.auth

import ai.trusend.sdk.Clock
import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.api.PublicApi
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sign-in refusal: retrying on a timer is useless. The chat still opens, with a line above the composer, and the token
 * is requested again before the next send.
 */
internal class AuthRefusal(val reason: Reason) : Exception(reason.name, null, false, false) {
    enum class Reason {
        /** The app host has not been added in the TruSend dashboard. */
        DOMAIN_NOT_ALLOWED,

        /** The organization requires sign-in, and `identify` has not been called. */
        SIGN_IN_REQUIRED,

        /** Any other refusal: the generic "chat is unavailable" line. */
        UNAVAILABLE,
    }
}

/**
 * The app's function from `identify`. `null` or an exception means no token right now: the visitor stays signed in,
 * the SDK will ask again.
 */
internal typealias TokenProvider = suspend () -> String?

/**
 * Who the visitor is and which token opens the socket. The token lives in memory only; only the anonymous `visitorId`
 * goes to disk, and only with consent.
 *
 * Runs on the SDK's serial dispatcher; [eraseStoredVisitor] may be called from any thread.
 *
 * @param host where the app's function runs. It may block, so never on the SDK's dispatcher.
 */
internal class Authenticator(
    private val appId: String,
    private val api: PublicApi,
    private val store: Store,
    private val clock: Clock,
    private val host: CoroutineScope,
) {
    private class Cached(val token: String, val expiresAt: Long?)

    private var provider: TokenProvider? = null
    private var visitor: String? = null
    private var granted = false

    /** The visitor has answered the question about storage, in this launch or an earlier one. */
    var isDecided = false
        private set
    private var loaded = false
    private var cached: Cached? = null

    /** Merge was already attempted in this launch and refused: retry on the next launch. */
    private var mergeRefused = false

    /**
     * Grows when the visitor changes. A token request started before that discards its result: otherwise the previous
     * person's token would land in memory and open the socket for the next one.
     */
    private var epoch = 0

    /** The first command of the core: the Keystore is slow, and `configure` runs on the main thread. */
    fun load() {
        if (loaded) return
        loaded = true
        val answer = store.get(CONSENT)
        isDecided = answer != null
        granted = answer == GRANTED
        // Without consent the value is not stored, whatever is left on disk.
        if (granted) visitor = store.get(VISITOR)?.takeIf(::isUuid) else store.set(VISITOR, null)
    }

    /** This device's anonymous visitor. Needed by the consent record; `null` means the visitor has no id yet. */
    val visitorId: String?
        get() {
            load()
            return visitor
        }

    val consent: Boolean
        get() {
            load()
            return granted
        }

    /** It is known whose token to ask for: the user has signed in, or the anonymous visitor has been here before. */
    val isKnown: Boolean get() = provider != null || visitorId != null

    /** Decline or withdrawal removes `visitorId` from disk; in memory it lives until the end of the launch. */
    fun setConsent(granted: Boolean) {
        load()
        this.granted = granted
        isDecided = true
        store.set(CONSENT, if (granted) GRANTED else "denied")
        store.set(VISITOR, if (granted) visitor else null)
    }

    /**
     * Logout, in the same step as the call: the stored `visitorId` does not wait for the command queue, so an app
     * killed right after logout does not resume the previous person's conversation.
     */
    fun eraseStoredVisitor() = store.set(VISITOR, null)

    /**
     * The caller closes the anonymous socket before this call: a message sent during the transfer would stay with the
     * anonymous visitor. The merge itself happens on the next token request.
     */
    fun identify(provider: TokenProvider) {
        this.provider = provider
        cached = null
        epoch += 1
    }

    /** The next anonymous visitor gets a new `visitorId`: otherwise their history would merge with the previous person. */
    fun logout() {
        provider = null
        cached = null
        epoch += 1
        mergeRefused = false
        forgetVisitor()
    }

    /**
     * Token for the socket.
     *
     * @param fresh do not take it from memory: renewal and gateway refusal.
     * @throws AuthRefusal final.
     * @throws ApiException retry after a pause.
     */
    suspend fun token(fresh: Boolean = false): String {
        // A minute of margin: the token must not expire between issue and SETUP.
        cached?.takeIf { !fresh && (it.expiresAt == null || it.expiresAt - clock.now() > 60_000) }?.let { return it.token }
        val started = epoch
        val token = provider?.let { identifiedToken(it, started) } ?: anonymousToken()
        stillCurrent(started)
        cached = Cached(token, JwtClaims.parse(token)?.expiresAt)
        return token
    }

    /** After every suspension: `identify` or `logout` may have run while the request was in flight. */
    private fun stillCurrent(started: Int) {
        if (started != epoch) throw ApiException.Unavailable("visitor changed while the token request was in flight")
    }

    private suspend fun anonymousToken(): String {
        val id = visitorId ?: UUID.randomUUID().toString().also {
            visitor = it
            if (consent) store.set(VISITOR, it)
        }
        try {
            return api.anonToken(appId, id)
        } catch (refused: ApiException.Refused) {
            throw AuthRefusal(
                when (refused.serverMessage) {
                    "Domain not allowed" -> AuthRefusal.Reason.DOMAIN_NOT_ALLOWED
                    "Anonymous access is not available" -> AuthRefusal.Reason.SIGN_IN_REQUIRED
                    else -> AuthRefusal.Reason.UNAVAILABLE
                },
            )
        }
    }

    private suspend fun identifiedToken(provider: TokenProvider, started: Int): String {
        var token = appToken(provider)
        stillCurrent(started)
        val anonymous = visitorId
        if (!consent || mergeRefused || anonymous == null) return token

        // Sign-in over an anonymous visitor. The anonymous token is reissued with the same `visitorId`: the old one may
        // be stale.
        val anonToken = try {
            api.anonToken(appId, anonymous)
        } catch (_: ApiException.Refused) {
            stillCurrent(started)
            mergeRefused = true // organization without anonymous access: nothing to merge
            return token
        }
        stillCurrent(started)
        try {
            try {
                api.mergeAnonymous(appId, token, anonToken)
            } catch (refused: ApiException.Refused) {
                if (refused.status != 401 || refused.reason != "token_stale") throw refused
                token = appToken(provider)
                stillCurrent(started)
                api.mergeAnonymous(appId, token, anonToken)
            }
            // The merge happened on the server, whoever the visitor is now: this anonymous visitor no longer exists.
            // Otherwise the next signed-in user would get the same history a second time. A new anonymous visitor is
            // left alone.
            if (visitorId == anonymous) forgetVisitor()
            stillCurrent(started)
        } catch (_: ApiException.Refused) {
            stillCurrent(started)
            // Sign-in without merge does not block the socket: the gateway itself rejects a bad token.
            mergeRefused = true
        }
        return token
    }

    /** The app's function may ignore cancellation or never return, so it runs aside; a late answer has nobody to go to. */
    private suspend fun appToken(provider: TokenProvider): String {
        val asking = host.async { provider() }
        val token = try {
            withTimeoutOrNull(PROVIDER_LIMIT) { asking.await() }
        } catch (error: Throwable) {
            // Cancelled is this request, not the app's own coroutine: that one is just a missing token.
            if (error is CancellationException && !asking.isCompleted) throw error
            null
        } finally {
            asking.cancel()
        }
        return token?.takeIf { it.isNotEmpty() } ?: throw ApiException.Unavailable("identify returned no token")
    }

    private fun forgetVisitor() {
        load()
        visitor = null
        store.set(VISITOR, null)
    }

    companion object {
        /** A network request in the app's function ends by itself within a minute, and it may need two. */
        const val PROVIDER_LIMIT = 120_000L
        const val VISITOR = "visitorId"
        const val CONSENT = "consent"
        const val GRANTED = "granted"

        private fun isUuid(value: String): Boolean = try {
            UUID.fromString(value).toString() == value
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
