package ai.trusend.sdk.chat

import ai.trusend.sdk.Core
import ai.trusend.sdk.rsocket.ConnectionSupervisor.Status
import ai.trusend.sdk.rsocket.RSocketException
import ai.trusend.sdk.sync.Destination
import ai.trusend.sdk.sync.SyncException
import ai.trusend.sdk.triggers.ProactiveSend
import ai.trusend.sdk.whole
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject

/** A message file: the answer of `media.download`. The link is temporary, so it lives only in memory. */
internal data class MediaInfo(val id: Long, val name: String, val mime: String, val size: Long, val url: String) {
    val isImage: Boolean get() = mime.startsWith("image/")
    val isVideo: Boolean get() = mime.startsWith("video/")
}

/** `NEW_MESSAGE` carries only `mediaId`: the name, the type and the link are asked for separately. */
internal class MediaLinks(private val session: ChatSession, private val folder: File) {
    private val items = mutableStateMapOf<Long, MediaInfo>()
    private val refused = mutableStateMapOf<Long, Unit>()
    private val loading = HashMap<Long, Job>()

    /** Pictures that did not load by a fresh link either: no new one is asked for them. */
    private val broken = HashSet<Long>()

    /** The file being downloaded after a tap. */
    var opening by mutableStateOf<Long?>(null)

    fun info(id: Long): MediaInfo? = items[id]
    fun isUnavailable(id: Long): Boolean = id in refused

    /** The visitor changed: the links and the files of the previous one are not offered to the next. */
    fun clear() {
        loading.values.forEach { it.cancel() }
        loading.clear()
        items.clear()
        refused.clear()
        broken.clear()
        opening = null
    }

    fun load(id: Long, again: Boolean = false) {
        if (again) refused -= id
        if (id in items || id in refused || loading[id]?.isActive == true) return
        loading[id] = session.scope.launch {
            while (id !in items && id !in refused) {
                val item = request(id)
                // A dropped connection does not make a file unavailable: it is asked for again.
                if (item != null) items[id] = item else if (session.core.status == Status.Open) refused[id] = Unit else delay(RETRY)
            }
        }
    }

    private suspend fun request(id: Long): MediaInfo? {
        val reply = attempt { session.core.call("media.download", "mediaId" to id) } ?: return null
        val url = reply.shown("downloadUrl").asWeb() ?: return null
        return MediaInfo(id, Attachments.safeName(reply.shown("fileName") ?: "file"), reply.shown("mimeType") ?: "application/octet-stream", reply.whole("fileSize") ?: 0, url)
    }

    /** A link lives for an hour: one that gave nothing is replaced with a fresh one. */
    private suspend fun renew(old: MediaInfo): MediaInfo? {
        val known = items[old.id] ?: return null
        if (known.url != old.url) return known // already replaced while this one was being tried
        return request(old.id)?.also { items[old.id] = it }
    }

    /** A tile's picture. It leaves memory when space is needed and is loaded again; by then its link may be dead. */
    suspend fun picture(info: MediaInfo): Bitmap? {
        Images.load(info.url)?.let { return it }
        if (info.id in broken) return null
        val image = renew(info)?.let { Images.load(it.url) }
        if (image == null) broken += info.id
        return image
    }

    /** The file on disk, for the viewer, another app or sharing. */
    suspend fun file(id: Long): File? {
        val started = session.core.visitorEpoch
        val info = items[id] ?: request(id)?.also { if (started == session.core.visitorEpoch) items[id] = it } ?: return null
        val target = File(folder, "media/$id/${info.name}")
        if (target.length() > 0) return target
        val isLoaded = download(info.url, target) || renew(info)?.let { download(it.url, target) } == true
        if (isLoaded && started == session.core.visitorEpoch) return target
        // The visitor changed during the download: the file does not stay in the folder that was just emptied.
        target.parentFile?.deleteRecursively()
        return null
    }

    private suspend fun download(url: String, target: File): Boolean = runInterruptible(Dispatchers.IO) {
        try {
            files.newCall(Request.Builder().url(url).build()).execute().use { response ->
                // The body of a refusal (an expired link, a deleted file) is not the file.
                if (!response.isSuccessful) return@use false
                target.parentFile?.mkdirs()
                val buffer = Buffer()
                var total = 0L
                target.outputStream().use { output ->
                    val source = response.body.source()
                    while (true) {
                        val read = source.read(buffer, 64 * 1024)
                        if (read < 0) break
                        total += read
                        if (total > MAX_DOWNLOAD) throw IOException()
                        buffer.writeTo(output)
                    }
                }
                true
            }
        } catch (_: IOException) {
            target.delete()
            false
        }
    }

    companion object {
        private const val RETRY = 2_000L

        /** Several times larger than anything the server accepts. */
        private const val MAX_DOWNLOAD = 4 * UploadRules.MAX_SIZE

        /**
         * Transfers to and from the file storage. The addresses come from the server, so nothing of the app goes with a
         * request: no cookies, no token, no cache. No limit on the whole transfer: 50 MB over a phone network take
         * minutes; a stalled one is stopped by the limits on a single read and write.
         */
        val files by lazy { Images.client.newBuilder().callTimeout(0, TimeUnit.SECONDS).build() }
    }
}

internal class UploadItem(val attachment: Attachment) {
    var progress by mutableFloatStateOf(0f)
    var mediaId by mutableStateOf<Long?>(null)
    var failed by mutableStateOf(false)
}

/**
 * Attachments of one send: the files are uploaded, then go out as one message or an album.
 *
 * @param onSent the message has left: for the screen it was sent from.
 */
internal class UploadBatch(
    val items: List<UploadItem>, val caption: String, val replyTo: Long?, val destination: Destination, val proactive: ProactiveSend?, val onSent: () -> Unit,
) {
    val id: String = UUID.randomUUID().toString()

    /** The real chat, once it is known. */
    var chatId: Long? = null

    /** All the files are on the server, but the message was not sent. */
    var sendFailed by mutableStateOf(false)
    val hasFailure: Boolean get() = sendFailed || items.any { it.failed }
    val uploaded: Int get() = items.count { it.mediaId != null }
}

/**
 * They belong to the core and not to the chat screen: a person who has sent a photo goes back to Home at once.
 *
 * ponytail: an upload lives as long as the process and the connection; WorkManager if people leave the app before it ends.
 */
internal class Uploads(private val core: Core, private val scope: CoroutineScope) {
    private val batches = mutableStateListOf<UploadBatch>()
    private val jobs = HashMap<String, Job>()

    /** The phone's network is shared between the files. */
    private val slots = Semaphore(3)

    fun of(destination: Destination?, chatId: Long?): List<UploadBatch> =
        batches.filter { it.destination == destination || (chatId != null && (it.chatId == chatId || it.destination == Destination.Chat(chatId))) }

    fun find(id: String): UploadBatch? = batches.firstOrNull { it.id == id }

    fun clear() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        batches.clear()
    }

    fun start(files: List<Attachment>, caption: String, replyTo: Long?, destination: Destination, proactive: ProactiveSend? = null, onSent: () -> Unit) {
        val batch = UploadBatch(files.map(::UploadItem), caption, replyTo, destination, proactive, onSent)
        batches += batch
        run(batch)
    }

    /** Repeats only what did not get through: uploaded files are not uploaded again. */
    fun retry(batch: UploadBatch) {
        batch.sendFailed = false
        run(batch)
    }

    fun discard(batch: UploadBatch) {
        jobs.remove(batch.id)?.cancel()
        remove(batch)
    }

    /** Sent or given up: the copies of the visitor's files are of no use any more. */
    private fun remove(batch: UploadBatch) {
        batches -= batch
        core.changed()
        scope.launch(Dispatchers.IO) { batch.items.forEach { it.attachment.delete() } }
    }

    private fun run(batch: UploadBatch) {
        if (jobs[batch.id]?.isActive == true) return
        batch.items.forEach { it.failed = false }
        jobs[batch.id] = scope.launch {
            // A file cannot be uploaded while there is no chat: the conversation first, then the attachments.
            val chat = attempt { core.ask { chatId(batch.destination) } }
            if (chat == null) return@launch batch.items.forEach { if (it.mediaId == null) it.failed = true }
            batch.chatId = chat
            core.changed() // the screen belongs to that chat from now on
            batch.items.filter { it.mediaId == null }.map { launch { slots.withPermit { upload(it, chat) } } }.forEach { it.join() }
            if (batch.items.all { it.mediaId != null }) finish(batch, chat)
        }
        core.changed()
    }

    private suspend fun upload(item: UploadItem, chat: Long) {
        val file = item.attachment
        item.progress = 0f
        try {
            val prepared = core.call(PREPARE, "fileName" to file.name, "fileSize" to file.size, "mimeType" to file.mime, "chatId" to chat)
            val mediaId = prepared.whole("mediaId")?.takeIf { it > 0 } ?: throw SyncException.Malformed(PREPARE)
            val tag = put(prepared.shown("uploadUrl").asWeb() ?: throw SyncException.Malformed(PREPARE), item)
            val (width, height) = if (file.isImage) runInterruptible(Dispatchers.IO) { Attachments.dimensions(file.file) } ?: (null to null) else null to null
            core.call("media.upload.confirm", "mediaId" to mediaId, "s3ETag" to tag, "width" to width, "height" to height)
            item.mediaId = mediaId
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            item.failed = true
        } catch (_: RSocketException) {
            item.failed = true
        } catch (error: SyncException) {
            if (error is SyncException.Malformed) core.report("${error.route}: unreadable response")
            item.failed = true
        }
    }

    /** @return the storage's tag of the file. */
    private suspend fun put(url: String, item: UploadItem): String? = runInterruptible(Dispatchers.IO) {
        val request = Request.Builder().url(url).put(Body(item)).build()
        MediaLinks.files.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                core.report("attachment upload: HTTP ${response.code}")
                throw IOException()
            }
            response.header("ETag")?.trim('"')
        }
    }

    private class Body(private val item: UploadItem) : RequestBody() {
        override fun contentType(): MediaType? = item.attachment.mime.toMediaTypeOrNull()
        override fun contentLength(): Long = item.attachment.size

        override fun writeTo(sink: BufferedSink) = item.attachment.file.source().use { source ->
            var sent = 0L
            while (true) {
                val read = source.read(sink.buffer, 64 * 1024)
                if (read < 0) break
                sent += read
                sink.emitCompleteSegments()
                val part = sent.toFloat() / contentLength()
                // Every five percent, not every packet.
                if (part - item.progress >= 0.05f) item.progress = part
            }
        }
    }

    /** One file goes as a regular message, several as an album. */
    private suspend fun finish(batch: UploadBatch, chat: Long) {
        val ids = batch.items.mapNotNull { it.mediaId }
        if (ids.size == 1) {
            core.send(batch.caption, Destination.Chat(chat), batch.replyTo, ids[0], batch.proactive)
            batch.onSent()
        } else {
            // Each file has its own idempotency key, the same on a retry.
            val items = JSONArray(ids.mapIndexed { index, id ->
                JSONObject().put("mediaId", id).put("clientMessageId", "${batch.id}-$index").put("caption", batch.caption.takeIf { index == 0 && it.isNotEmpty() })
            })
            if (attempt { core.call("media.group.send", "chatId" to chat, "items" to items, "replyToMessageId" to batch.replyTo, *batch.proactive?.fields.orEmpty()) } == null) {
                batch.sendFailed = true
                return
            }
        }
        remove(batch)
    }

    private companion object {
        const val PREPARE = "media.upload.prepare"
    }
}
