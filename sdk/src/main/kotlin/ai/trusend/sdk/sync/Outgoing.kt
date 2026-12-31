package ai.trusend.sdk.sync

import ai.trusend.sdk.api.SDK_VERSION
import ai.trusend.sdk.cut
import ai.trusend.sdk.loggedCode
import ai.trusend.sdk.triggers.ProactiveSend
import org.json.JSONObject

internal sealed interface Destination {
    data class Chat(val id: Long) : Destination

    /** The visitor's first conversation: `chat.start`, idempotent. */
    data object First : Destination

    /** A new conversation: `chats.create`. The key is the new conversation screen: all its messages go to one chat. */
    data class New(val key: String) : Destination
}

/** A visitor's message that is not yet in the chat log. */
internal data class OutgoingMessage(
    /** `clientMessageId`: UUID v4, one per message, unchanged across retries. */
    val id: String,
    val destination: Destination,
    /** The real chat. For the first message it appears after `chat.start` or `chats.create`. */
    val chatId: Long?,
    /** Empty only with [mediaId]. */
    val text: String,
    /** Wall clock, ms. */
    val queuedAt: Long,
    val state: State = State.Sending,
    /** The message it answers. */
    val replyTo: Long? = null,
    /** An uploaded file. */
    val mediaId: Long? = null,
    /** The trigger's message it answers. */
    val proactive: ProactiveSend? = null,
) {
    sealed interface State {
        /** Queued or in flight. Without a connection it waits for one rather than failing. */
        data object Sending : State

        /** The server accepted it; its event has not reached the log yet. */
        data class Sent(val pts: Long) : State
        data class Failed(val why: Failure) : State
    }

    sealed interface Failure {
        /** The server refused. The code, if it named one: `SENSITIVE_DATA_DETECTED` and others. */
        data class Refused(val code: String?) : Failure

        /** The open conversations limit. */
        data object ConversationLimit : Failure

        /** Not sent while the server remembers `clientMessageId`: further retries only on a person's command. */
        data object Expired : Failure

        /** Caused by the visitor or the network, not by the SDK or its server. */
        val isExpected: Boolean get() = this !is Refused || code == "SENSITIVE_DATA_DETECTED"

        val logged: String
            get() = when (this) {
                is Refused -> "refused, ${code.loggedCode}"
                ConversationLimit -> "conversation limit"
                Expired -> "expired"
            }
    }
}

/**
 * The `app` object in `chat.send`: a snapshot of the host app. Sent in full with every message: the received object
 * replaces the snapshot on the server entirely.
 */
internal data class AppContext(
    val osVersion: String? = null,
    val appVersion: String? = null,
    val packageName: String? = null,
    val deviceModel: String? = null,
    /** From `setScreen`. */
    val screen: String? = null,
) {
    /** The server rejects a field over the limit, or an unknown one, together with the whole message. */
    fun encoded(): JSONObject = JSONObject().put("platform", "ANDROID").put("sdkVersion", SDK_VERSION)
        .put("osVersion", osVersion?.cut(64)).put("appVersion", appVersion?.cut(64)).put("bundleId", packageName?.cut(255))
        .put("deviceModel", deviceModel?.cut(128)).put("screen", screen?.cut(512))
}
