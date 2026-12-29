package ai.trusend.sdk.rsocket

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.trySendBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** Binary WebSocket messages. An interface for testing the connection without a network. */
internal interface Transport {
    /** Closed with an error when the socket is closed or dropped. */
    val incoming: ReceiveChannel<ByteString>

    /** Queued in call order, before the handshake completes too. */
    fun send(message: ByteString)

    /** Returns when the handshake is over; on a socket that did not open, never. */
    suspend fun awaitOpen()

    fun close()
}

/**
 * A socket to the gateway.
 *
 * @param origin `https://<app host>`: from it the server records the app's connection, including for a signed-in
 *   visitor, who has no anonymous token.
 */
internal class OkHttpTransport(client: OkHttpClient, url: String, origin: String) : Transport {
    // Bounded: when the SDK does not keep up, the reader thread waits and so does the server.
    private val messages = Channel<ByteString>(64)
    override val incoming: ReceiveChannel<ByteString> get() = messages

    private val opened = CompletableDeferred<Unit>()

    private val socket = client.newWebSocket(
        Request.Builder().url(url).header("Origin", origin).build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
            }

            // The protocol has no text messages: `onMessage(String)` is not overridden, they are skipped.
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // ponytail: OkHttp has no limit of its own and has already read the message by now.
                if (bytes.size > MAX_MESSAGE) {
                    end("message too large")
                    webSocket.cancel()
                } else {
                    messages.trySendBlocking(bytes)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                end("closed by the server, $code")
                webSocket.close(NORMAL, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // The class without the text: system error texts can contain addresses.
                end(t.javaClass.simpleName + (response?.let { ", HTTP ${it.code}" } ?: ""))
            }
        },
    )

    override fun send(message: ByteString) {
        // `false` means the socket is over: `incoming` tells about it.
        socket.send(message)
    }

    override suspend fun awaitOpen() = opened.await()

    override fun close() {
        messages.cancel()
        // Before the handshake `close` would still connect and send what is queued, the visitor's token included.
        if (opened.isCompleted) socket.close(NORMAL, null) else socket.cancel()
    }

    private fun end(what: String) {
        messages.close(RSocketException.Dropped(what))
    }

    private companion object {
        const val NORMAL = 1000
        const val MAX_MESSAGE = 2 shl 20
    }
}
