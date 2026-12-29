package ai.trusend.sdk.rsocket

import ai.trusend.sdk.parseObject
import ai.trusend.sdk.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

/** How a connection or a request ended. An expected outcome, not a crash: no stack trace is collected. */
internal sealed class RSocketException(message: String) : Exception(message, null, false, false) {
    /** The SDK closed the connection itself. No reconnect is started. */
    data object ClosedLocally : RSocketException("closed locally")

    /** A read or write error, or a close by the server. */
    data class Dropped(val what: String) : RSocketException(what)

    /** [Frame.LIFETIME] without a single frame from the server. */
    data object KeepaliveTimeout : RSocketException("keepalive timeout")

    /** `ERROR` on stream 0: the server refused the connection. */
    data class Rejected(val error: RemoteError) : RSocketException("connection rejected")

    /** `ERROR` on a request stream. */
    data class Remote(val error: RemoteError) : RSocketException("request refused")

    data object TimedOut : RSocketException("timed out")

    data object ResponseTooLarge : RSocketException("response too large")
}

internal data class RemoteError(val code: Int, val message: String) {
    /**
     * Gateway refusal: the message is JSON `{"code","message","retryable"}`. On a request stream it arrives with code
     * `0x201`, a SETUP refusal on stream 0 with code `0x003`, so the frame code is not checked here.
     */
    val gateway: GatewayError?
        get() {
            val json = parseObject(message) ?: return null
            return GatewayError(json.text("code") ?: return null, json.opt("retryable") as? Boolean ?: return null)
        }
}

internal data class GatewayError(val code: String, val retryable: Boolean)

/** Everything synchronization needs from one connection. */
internal interface SyncChannel {
    /** A request with one response. An empty response is empty data. */
    suspend fun request(route: String, body: ByteString): ByteString

    /** A request without a response: typing. Lost without a trace if the connection is over. */
    fun signal(route: String, body: ByteString)

    /** Subscription to `updates`. When it returns, the subscribe frame is already queued ahead of later requests. */
    fun updates(): ReceiveChannel<ByteString>

    /** This connection is over: the supervisor opens a new one after a pause. */
    fun close()
}

/**
 * One RSocket connection over WebSocket: SETUP, requests, stream, keepalive. Lives from [start] to the first end;
 * reconnecting means a new connection, handled by the layer above.
 *
 * Not thread-safe: everything runs on the SDK's serial dispatcher, the one of [scope].
 */
internal class RSocketConnection(
    private val transport: Transport,
    private val token: String,
    private val scope: CoroutineScope,
    /** Monotonic, ms. */
    private val elapsed: () -> Long,
) : SyncChannel {
    private class Request {
        val reply = CompletableDeferred<ByteString>()
        val buffer = Buffer()
    }

    private class Stream {
        val elements = Channel<ByteString>(Channel.UNLIMITED)
        val buffer = Buffer()
    }

    private val requests = HashMap<Int, Request>()
    private val streams = HashMap<Int, Stream>()
    private val ended = CompletableDeferred<RSocketException>()
    private var nextStreamId = 1
    private var lastReceived = elapsed()
    private var work: Job? = null

    /** The reason the connection is over, `null` while it lives. */
    var end: RSocketException? = null
        private set

    suspend fun awaitEnd(): RSocketException = ended.await()

    /**
     * Sends SETUP and starts reading and keepalive. The protocol has no SETUP acknowledgement: a refusal arrives as an
     * `ERROR` frame on stream 0, success shows in the first response.
     */
    fun start() {
        if (work != null || end != null) return
        send(Frame.Setup(token))
        lastReceived = elapsed()
        work = scope.launch {
            launch {
                while (true) {
                    delay(Frame.KEEPALIVE_INTERVAL.toLong())
                    // After the process was frozen in the background, the same check immediately shows a dead connection.
                    if (elapsed() - lastReceived > Frame.LIFETIME) finish(RSocketException.KeepaliveTimeout) else send(Frame.Keepalive(respond = true))
                }
            }
            try {
                for (message in transport.incoming) handle(message)
                finish(RSocketException.Dropped("end of stream"))
            } catch (error: RSocketException) {
                finish(error)
            }
        }
    }

    override suspend fun request(route: String, body: ByteString): ByteString {
        end?.let { throw it }
        val id = takeStreamId()
        val request = Request()
        requests[id] = request
        send(Frame.RequestResponse(id, route, body))
        try {
            return withTimeoutOrNull(REQUEST_TIMEOUT) { request.reply.await() } ?: throw RSocketException.TimedOut
        } finally {
            // Still registered: timeout, cancellation or a response that is too large. The answer is no longer awaited.
            if (requests.remove(id) != null) send(Frame.Cancel(id))
        }
    }

    override fun signal(route: String, body: ByteString) = send(Frame.FireAndForget(takeStreamId(), route, body))

    /**
     * Closing without an error means the server closed the stream (`COMPLETE`): for `updates` it is the normal
     * "reconnect and catch up" signal. Cancelling the channel sends `CANCEL` to the server.
     */
    override fun updates(): ReceiveChannel<ByteString> {
        val stream = Stream()
        end?.let {
            stream.elements.close(it)
            return stream.elements
        }
        val id = takeStreamId()
        streams[id] = stream
        stream.elements.invokeOnClose { if (streams.remove(id) != null) send(Frame.Cancel(id)) }
        send(Frame.RequestStream(id, UNBOUNDED, "updates", EMPTY_OBJECT))
        return stream.elements
    }

    override fun close() = finish(RSocketException.ClosedLocally)

    private fun handle(raw: ByteString) {
        if (end != null) return
        lastReceived = elapsed()
        when (val frame = Frame.decode(raw)) {
            is Frame.Keepalive -> if (frame.respond) send(Frame.Keepalive(respond = false))
            is Frame.Payload -> {
                requests[frame.streamId]?.let { receiveResponse(it, frame) }
                streams[frame.streamId]?.let { receiveElement(it, frame) }
            }
            is Frame.Error -> {
                val error = RemoteError(frame.code, frame.message)
                if (frame.streamId == 0) return finish(RSocketException.Rejected(error))
                requests.remove(frame.streamId)?.reply?.completeExceptionally(RSocketException.Remote(error))
                streams.remove(frame.streamId)?.elements?.close(RSocketException.Remote(error))
            }
            else -> Unit // an unknown frame is skipped
        }
    }

    /**
     * A response ends in one of three ways: `NEXT|COMPLETE`; `NEXT`, then `COMPLETE`; `NEXT|FOLLOWS` fragments and a
     * final `NEXT|COMPLETE`.
     */
    private fun receiveResponse(request: Request, frame: Frame.Payload) {
        request.buffer.write(frame.data)
        if (request.buffer.size > MAX_RESPONSE) {
            request.reply.completeExceptionally(RSocketException.ResponseTooLarge)
        } else if (frame.complete && !frame.follows) {
            requests.remove(frame.streamId)
            request.reply.complete(request.buffer.readByteString())
        }
    }

    private fun receiveElement(stream: Stream, frame: Frame.Payload) {
        stream.buffer.write(frame.data)
        if (stream.buffer.size > MAX_RESPONSE) {
            stream.elements.close(RSocketException.ResponseTooLarge)
            return
        }
        if (frame.follows) return
        if (frame.next || stream.buffer.size > 0) stream.elements.trySend(stream.buffer.readByteString())
        if (frame.complete) {
            streams.remove(frame.streamId)
            stream.elements.close()
        }
    }

    private fun takeStreamId(): Int = nextStreamId.also { nextStreamId += 2 }

    private fun send(frame: Frame) {
        if (end == null) transport.send(frame.encoded())
    }

    private fun finish(reason: RSocketException) {
        if (end != null) return
        end = reason
        transport.close()
        val (waiting, open) = requests.values.toList() to streams.values.toList()
        requests.clear()
        streams.clear()
        waiting.forEach { it.reply.completeExceptionally(reason) }
        open.forEach { it.elements.close(reason) }
        ended.complete(reason)
        work?.cancel()
    }

    companion object {
        const val MAX_RESPONSE = 1 shl 20
        const val REQUEST_TIMEOUT = 15_000L

        /** The maximum: the `updates` stream runs without `REQUEST_N`. */
        const val UNBOUNDED = Int.MAX_VALUE
        val EMPTY_OBJECT: ByteString = "{}".encodeUtf8()
    }
}
