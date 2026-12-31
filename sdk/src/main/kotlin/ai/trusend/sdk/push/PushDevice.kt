package ai.trusend.sdk.push

import ai.trusend.sdk.Log
import ai.trusend.sdk.api.ApiException
import ai.trusend.sdk.api.PublicApi
import ai.trusend.sdk.auth.Store
import ai.trusend.sdk.cut
import ai.trusend.sdk.encoded
import ai.trusend.sdk.flag
import ai.trusend.sdk.parseObject
import ai.trusend.sdk.rsocket.RSocketException
import ai.trusend.sdk.rsocket.SyncChannel
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

/**
 * The installation of the app that push notifications are sent to.
 *
 * `sdk.device.register` goes after every SETUP and binds the installation to the visitor of the connection. Without a
 * socket the token is changed by `POST /public/sdk/device/update`; with `token: null` it removes the installation. An
 * installation belongs to one visitor: a logout starts a new one, so its removal never races the next person's
 * registration, and the identifier does not connect the two.
 *
 * It is stored whatever the consent to storage is: it is what lets the notifications be stopped again. Kept in memory
 * only, every launch would leave one more installation with the same token on the server, and every reply would arrive
 * once per launch.
 *
 * Thread-safe: `logout` lets the installation go in the same step as the call, on the main thread.
 */
internal class PushDevice(
    private val appId: String, private val api: PublicApi, private val store: Store, private val log: Log,
    private val packageName: String, private val appVersion: String?, private val locale: () -> String,
) {
    /** @property token what the server has; `null` also while a registration is unanswered. */
    private class Installation(val id: String, val token: String?)

    private class Update(val installation: String, val token: String?, val visitor: Int)

    /** Not read yet: the storage opens with the first unlock of the device. */
    private var isLoaded = false
    private var current: Installation? = null

    /** Everything the server may know: [current] and the installations of visitors who left, until they are removed. */
    private var known = emptyList<String>()

    /** From the app. It belongs to the device and not to the visitor, and Firebase names it once: hence the disk. */
    private var token: String? = null

    /**
     * From a visitor change until the previous person's sockets are closed. Nothing goes to the server meanwhile: a new
     * installation would be bound to the person who is leaving, and a removed one could be bound again.
     */
    private var isHeld = false

    /** Grows on visitor change: an answer to the previous session's request does not touch the state. */
    @get:Synchronized
    var epoch = 0
        private set
    private val occasions = Channel<Unit>(Channel.CONFLATED)

    @Synchronized
    fun load() {
        if (isLoaded) return
        val stored = store.get(INSTALLATION)?.split(' ', limit = 2)
        // Left before the storage could be read: whoever is there belongs to the previous visitor.
        if (hasLeft) store.set(INSTALLATION, null) else if (stored != null) current = Installation(stored[0], stored.getOrNull(1))
        known = store.get(INSTALLATIONS)?.split(',').orEmpty()
        token = store.get(TOKEN)
        isLoaded = true
    }

    private var hasLeft = false

    /** A logout has not reached the server: a notification may still be the previous person's. */
    @get:Synchronized
    val isRemovalPending: Boolean get() = known.any { it != current?.id }

    /**
     * Without an installation no reply can be for whoever is here: it was sent to a visitor who left and waited for the
     * network. The installation is written down before the server learns of it, so a live one is never missed.
     */
    @get:Synchronized
    val isRegistered: Boolean get() = current != null

    @Synchronized
    fun visitorChanged() {
        epoch += 1
        isHeld = true
    }

    /**
     * The logout: everything known but not current is to be removed. A plain delete on disk, so an app killed right after
     * the call still removes it at the next launch.
     */
    @Synchronized
    fun visitorLeft() {
        visitorChanged()
        hasLeft = !isLoaded
        current = null
        store.set(INSTALLATION, null)
    }

    /** The previous person's sockets are closed: the next SETUP registers the device for whoever comes. */
    @Synchronized
    fun visitorArrived() {
        isHeld = false
        tellServer()
    }

    /** @param live the open connection. Without one the server learns the token past the socket. */
    suspend fun setToken(new: String?, live: SyncChannel?) {
        if (!remember(new)) return
        if (live != null) register(live) else tellServer()
    }

    @Synchronized
    private fun remember(new: String?): Boolean {
        if (new == token) return false
        token = new
        store.set(TOKEN, new)
        return !isHeld
    }

    // region On a socket

    /**
     * After SETUP. The token may be `null`: the installation is bound even before there is permission for notifications.
     *
     * @param visitor the [epoch] the connection was opened under: one of the previous person registers nothing.
     */
    suspend fun register(connection: SyncChannel, visitor: Int = epoch) {
        val sent = prepare(visitor) ?: return
        val body = JSONObject().put("installationId", sent.id).put("platform", "ANDROID").put("bundleId", packageName.cut(255))
            .put("token", sent.token ?: JSONObject.NULL).put("locale", locale().takeIf { it.length in 1..35 }).put("appVersion", appVersion?.cut(100)?.ifBlank { null })
        val reply = try {
            connection.request("sdk.device.register", body.encoded())
        } catch (_: RSocketException) {
            return log.info("push device not registered: request failed")
        }
        // The server's free text does not go to the log.
        if (parseObject(reply.utf8())?.flag("success") != true) return log.failure("push device not registered: refused")
        if (bound(sent, visitor)) log.info("push device registered, token ${if (sent.token == null) "not sent" else "sent"}")
    }

    /** What to register. Written down before the request: the server may bind the installation and its answer be lost. */
    @Synchronized
    private fun prepare(visitor: Int): Installation? {
        if (!isLoaded || isHeld || visitor != epoch || packageName.isEmpty()) return null
        val id = current?.id ?: UUID.randomUUID().toString().also {
            // ponytail: the last 5 logouts that have not reached the server; older ones stay bound until their token dies.
            keep(known.takeLast(5) + it)
            save(Installation(it, null))
        }
        return Installation(id, token)
    }

    @Synchronized
    private fun bound(sent: Installation, visitor: Int): Boolean {
        if (visitor != epoch) return false
        if (current?.token != sent.token) save(sent)
        return true
    }

    // endregion
    // region Past the socket

    /**
     * An occasion to tell the server what it does not know yet: a logout, a launch, the app on screen again, a network.
     */
    fun tellServer() {
        occasions.trySend(Unit)
    }

    /** Never ends. An occasion that comes during a request is not lost: one more round follows. */
    suspend fun work() {
        for (occasion in occasions) while (true) if (!tell(next() ?: break)) break
    }

    /** Removals first; then a token changed without a socket. */
    @Synchronized
    private fun next(): Update? {
        if (!isLoaded || isHeld) return null
        known.firstOrNull { it != current?.id }?.let { return Update(it, null, epoch) }
        return current?.takeIf { it.token != token }?.let { Update(it.id, token, epoch) }
    }

    /** @return `false`: no answer. The rest would wait just as long, the next occasion repeats them all. */
    private suspend fun tell(update: Update): Boolean {
        val what = if (update.token == null) "unlinked" else "token updated"
        try {
            api.deviceUpdate(appId, update.installation, update.token)
            log.info("push device $what")
        } catch (error: ApiException) {
            // 400 is the contract's only final answer: the request itself is malformed, and repeated it would hold the
            // list forever. Any other 4xx comes from the edge in front of the server and says nothing about the installation.
            if ((error as? ApiException.Refused)?.status != 400) {
                log.info("push device not $what: request failed, will retry")
                return false
            }
            log.error("push device not $what: refused")
        }
        told(update)
        return true
    }

    @Synchronized
    private fun told(update: Update) {
        if (update.token == null) {
            // Without a token the server deletes the installation entirely.
            if (current?.id == update.installation) save(null)
            keep(known - update.installation)
        } else if (update.visitor == epoch) {
            save(Installation(update.installation, update.token))
        }
    }

    // endregion

    private fun save(installation: Installation?) {
        current = installation
        store.set(INSTALLATION, installation?.run { if (token == null) id else "$id $token" })
    }

    private fun keep(ids: List<String>) {
        known = ids
        store.set(INSTALLATIONS, ids.joinToString(",").ifEmpty { null })
    }

    companion object {
        const val INSTALLATION = "installation"
        const val INSTALLATIONS = "installations"
        const val TOKEN = "push-token"
    }
}
