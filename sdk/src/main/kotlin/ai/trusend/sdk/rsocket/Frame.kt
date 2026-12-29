package ai.trusend.sdk.rsocket

import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

/**
 * RSocket 1.0 frames that the client sends and receives. One frame is one binary WebSocket message, without the
 * three-byte length prefix. The bytes are checked against `frames.json` in the tests.
 */
internal sealed interface Frame {
    data class Setup(val token: String) : Frame
    data class RequestResponse(val streamId: Int, val route: String, val data: ByteString) : Frame
    data class FireAndForget(val streamId: Int, val route: String, val data: ByteString) : Frame
    data class RequestStream(val streamId: Int, val initialRequestN: Int, val route: String, val data: ByteString) : Frame
    data class RequestN(val streamId: Int, val n: Int) : Frame
    data class Cancel(val streamId: Int) : Frame
    data class Keepalive(val respond: Boolean) : Frame
    data class Payload(
        val streamId: Int, val data: ByteString,
        val next: Boolean = false, val complete: Boolean = false, val follows: Boolean = false,
    ) : Frame
    data class Error(val streamId: Int, val code: Int, val message: String) : Frame

    /** The client sends everything except [Payload] and [Error]: their encoding is for tests that play the server. */
    fun encoded(): ByteString {
        val out = Buffer()
        when (this) {
            is Setup -> {
                // The authorization entry uses the full type name, not the well-known type code.
                val entry = Buffer().writeByte(AUTH_MIME.length - 1).writeUtf8(AUTH_MIME).writeSized(token.encodeUtf8())
                out.writeHeader(0, SETUP, METADATA).writeShort(1).writeShort(0)
                    .writeInt(KEEPALIVE_INTERVAL).writeInt(LIFETIME)
                    .writeByte(METADATA_MIME.length).writeUtf8(METADATA_MIME)
                    .writeByte(DATA_MIME.length).writeUtf8(DATA_MIME)
                    .writeSized(entry.readByteString())
            }
            is RequestResponse -> out.writeHeader(streamId, REQUEST_RESPONSE, METADATA).writeRoute(route).write(data)
            is FireAndForget -> out.writeHeader(streamId, FIRE_AND_FORGET, METADATA).writeRoute(route).write(data)
            is RequestStream ->
                out.writeHeader(streamId, REQUEST_STREAM, METADATA).writeInt(initialRequestN).writeRoute(route).write(data)
            is RequestN -> out.writeHeader(streamId, REQUEST_N, 0).writeInt(n)
            is Cancel -> out.writeHeader(streamId, CANCEL, 0)
            is Keepalive -> out.writeHeader(0, KEEPALIVE, if (respond) FOLLOWS_OR_RESPOND else 0).writeLong(0)
            is Payload -> {
                val flags = (if (next) NEXT else 0) or (if (complete) COMPLETE else 0) or (if (follows) FOLLOWS_OR_RESPOND else 0)
                out.writeHeader(streamId, PAYLOAD, flags).write(data)
            }
            is Error -> out.writeHeader(streamId, ERROR, 0).writeInt(code).writeUtf8(message)
        }
        return out.readByteString()
    }

    companion object {
        const val KEEPALIVE_INTERVAL = 30_000
        const val LIFETIME = 90_000

        private const val METADATA_MIME = "message/x.rsocket.composite-metadata.v0"
        private const val DATA_MIME = "application/json"
        private const val AUTH_MIME = "message/x.rsocket.authentication.bearer.v0"

        private const val SETUP = 0x01
        private const val KEEPALIVE = 0x03
        private const val REQUEST_RESPONSE = 0x04
        private const val FIRE_AND_FORGET = 0x05
        private const val REQUEST_STREAM = 0x06
        private const val REQUEST_N = 0x08
        private const val CANCEL = 0x09
        private const val PAYLOAD = 0x0A
        private const val ERROR = 0x0B

        private const val METADATA = 0x100
        private const val FOLLOWS_OR_RESPOND = 0x80
        private const val COMPLETE = 0x40
        private const val NEXT = 0x20

        /** `null`: a frame of unknown type or a truncated one. It is skipped, the connection lives on. */
        fun decode(raw: ByteString): Frame? {
            if (raw.size < 6) return null
            val input = Buffer().write(raw)
            val streamId = input.readInt()
            val word = input.readShort().toInt() and 0xFFFF
            val flags = word and 0x3FF
            return when (word shr 10) {
                KEEPALIVE -> Keepalive(respond = flags and FOLLOWS_OR_RESPOND != 0)
                PAYLOAD -> {
                    if (flags and METADATA != 0) {
                        if (input.size < 3) return null
                        val length = (input.readByte().toLong() and 0xFF shl 16) or (input.readShort().toLong() and 0xFFFF)
                        if (input.size < length) return null
                        input.skip(length)
                    }
                    Payload(
                        streamId, input.readByteString(),
                        next = flags and NEXT != 0, complete = flags and COMPLETE != 0, follows = flags and FOLLOWS_OR_RESPOND != 0,
                    )
                }
                ERROR -> if (input.size < 4) null else Error(streamId, input.readInt(), input.readUtf8())
                else -> null
            }
        }

        private fun Buffer.writeHeader(streamId: Int, type: Int, flags: Int): Buffer =
            writeInt(streamId).writeShort(type shl 10 or flags)

        /** Bytes with a three-byte length in front. */
        private fun Buffer.writeSized(data: ByteString): Buffer =
            writeByte(data.size shr 16).writeShort(data.size and 0xFFFF).write(data)

        /** Composite metadata with a single routing entry. Its type is a well-known code: `0x80 | 0x7E`. */
        private fun Buffer.writeRoute(route: String): Buffer {
            val tag = Buffer().writeByte(route.length).writeUtf8(route).readByteString()
            return writeSized(Buffer().writeByte(0xFE).writeSized(tag).readByteString())
        }
    }
}
