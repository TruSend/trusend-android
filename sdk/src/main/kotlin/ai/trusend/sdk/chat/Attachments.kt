package ai.trusend.sdk.chat

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** A file the visitor is about to send: a copy in the SDK's folder, without what the camera wrote about the place. */
internal data class Attachment(val file: File, val mime: String, val size: Long) {
    val name: String get() = file.name
    val isImage: Boolean get() = mime.startsWith("image/")

    fun delete() {
        file.delete()
        file.parentFile?.delete() // each copy has a folder of its own
    }
}

/** What became of a picked file: a copy of it, or the string key of the refusal. */
internal class Picked(val file: Attachment?, val problem: String?)

/** Visitor files on disk. All of them are in one folder of the cache, and it is emptied on a visitor change. */
internal class Attachments(context: Context) {
    private val resolver: ContentResolver = context.contentResolver
    private val folder = folder(context)

    /** Where the camera app writes. One place, known in advance: the app may be stopped while the camera is open. */
    fun cameraFile(): File = File(folder, CAMERA).apply { parentFile?.mkdirs() }

    suspend fun fromCamera(): Picked? = runInterruptible(Dispatchers.IO) {
        val source = cameraFile()
        try {
            if (source.length() == 0L) null else photo(source.inputStream(), "photo-${System.currentTimeMillis() / 1000}")
        } finally {
            source.delete()
        }
    }

    /** The address lives only as long as the screen that picked it, so the file is copied at once. */
    suspend fun copy(source: Uri): Picked = runInterruptible(Dispatchers.IO) {
        try {
            val name = nameOf(source)
            val extension = name.fileExtension()
            when (extension) {
                "jpg", "jpeg", "png", "webp", "bmp", "heic", "heif", "avif", "tif", "tiff" -> photo(open(source), name.substringBeforeLast('.'), extension == "png")
                "mp4", "mov", "m4v", "3gp" -> video(source, name.substringBeforeLast('.'))
                // Refused by its type: nothing to copy.
                else -> UploadRules.problem(extension, 0, 0)?.let { Picked(null, it) } ?: plain(source, name)
            }
        } catch (_: IOException) {
            UNREADABLE
        } catch (_: SecurityException) {
            UNREADABLE // the other app took its permission back
        } catch (_: IllegalStateException) {
            UNREADABLE // the other app's provider failed
        } catch (_: IllegalArgumentException) {
            UNREADABLE
        }
    }

    private fun open(source: Uri): InputStream = resolver.openInputStream(source) ?: throw IOException()

    private fun nameOf(source: Uri): String {
        val shown = resolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        val name = safeName(shown ?: source.lastPathSegment ?: "file")
        val extension = name.fileExtension()
        if (extension in UploadRules.types || extension in UploadRules.openable) return name
        // A gallery may give a file without an extension: its type is then all there is.
        val type = resolver.getType(source)
        val known = UploadRules.types.entries.firstOrNull { it.value == type }?.key ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
        return if (extension.isEmpty() && known != null) "$name.$known" else name
    }

    /** Written anew: neither the place nor the camera goes with it, and the server does not accept HEIC. */
    private fun photo(source: InputStream, name: String, isDrawing: Boolean = false): Picked {
        val data = source.use { ByteArrayOutputStream().also { copy(source, it) }.toByteArray() }
        if (data.size > UploadRules.MAX_SIZE) return Picked(null, "attachment.error.tooLarge")
        val picture = try {
            Images.decode(data, 4096)
        } catch (_: OutOfMemoryError) {
            try {
                Images.decode(data, 2048)
            } catch (_: OutOfMemoryError) {
                null
            }
        } ?: return UNREADABLE
        val isPng = isDrawing && picture.hasAlpha()
        return write("$name.${if (isPng) "png" else "jpg"}") { picture.compress(if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 85, it) }
    }

    private fun plain(source: Uri, name: String): Picked = open(source).use { input -> write(name) { copy(input, it) } }

    private fun write(name: String, content: (OutputStream) -> Unit): Picked {
        val file = newFile(name)
        try {
            file.outputStream().use(content)
        } catch (error: IOException) {
            file.parentFile?.deleteRecursively()
            throw error
        }
        return picked(file)
    }

    private fun picked(file: File): Picked {
        val extension = file.name.fileExtension()
        val problem = UploadRules.problem(extension, file.length(), 0)
        if (problem == null) return Picked(Attachment(file, UploadRules.types.getValue(extension), file.length()), null)
        file.parentFile?.deleteRecursively()
        return Picked(null, problem)
    }

    private fun newFile(name: String): File = File(folder, "upload/${UUID.randomUUID()}/$name").apply { parentFile?.mkdirs() }

    /**
     * A video goes out without the place where it was shot: only its picture and sound move to a new file, as they are.
     * What cannot be cleaned is not sent.
     */
    private fun video(source: Uri, name: String): Picked = resolver.openFileDescriptor(source, "r")?.use { input ->
        if (input.statSize > UploadRules.MAX_SIZE + SLACK) return Picked(null, "attachment.error.tooLarge")
        val file = newFile("$name.mp4")
        try {
            remux(input, file)
            picked(file)
        } catch (error: Exception) {
            // The system parser and writer throw everything there is on a damaged file.
            file.parentFile?.deleteRecursively()
            if (error is InterruptedException) throw error
            UNREADABLE
        }
    } ?: UNREADABLE

    private fun remux(input: ParcelFileDescriptor, file: File) {
        val source = MediaExtractor()
        val target = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            source.setDataSource(input.fileDescriptor)
            var space = 1 shl 20
            val tracks = HashMap<Int, Int>()
            for (index in 0 until source.trackCount) {
                val format = source.getTrackFormat(index)
                val type = format.getString(MediaFormat.KEY_MIME).orEmpty()
                // The other tracks are the camera's records, the place among them.
                if (!type.startsWith("video/") && !type.startsWith("audio/")) continue
                tracks[index] = target.addTrack(format)
                source.selectTrack(index)
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) space = maxOf(space, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            }
            if (tracks.isEmpty()) throw IOException()
            target.setOrientationHint(rotation(input))
            target.start()
            val buffer = ByteBuffer.allocate(space)
            val sample = MediaCodec.BufferInfo()
            while (true) {
                val size = source.readSampleData(buffer, 0)
                if (size < 0) break
                if (Thread.interrupted()) throw InterruptedException()
                val isKey = source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                sample.set(0, size, source.sampleTime, if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                target.writeSampleData(tracks.getValue(source.sampleTrackIndex), buffer, sample)
                source.advance()
            }
            target.stop()
        } finally {
            source.release()
            target.release()
        }
    }

    private fun rotation(input: ParcelFileDescriptor): Int {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(input.fileDescriptor)
            return reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } finally {
            reader.release()
        }
    }

    companion object {
        private const val CAMERA = "camera/photo.jpg"

        /** Room for the metadata that will not get into the copy. */
        private const val SLACK = 5L shl 20
        private val UNREADABLE = Picked(null, "attachment.error.unsupportedType")

        fun folder(context: Context): File = File(context.cacheDir, "ai.trusend.sdk")

        /** @param isStart the app has just started: a photo the visitor was taking when it was stopped is still awaited. */
        fun erase(context: Context, isStart: Boolean) {
            folder(context).listFiles()?.filter { !isStart || it.name != "camera" }?.forEach(File::deleteRecursively)
        }

        /** Stops one byte past the limit: a larger file is refused, there is no reason to read it to the end. */
        private fun copy(from: InputStream, to: OutputStream) {
            val buffer = ByteArray(64 * 1024)
            var left = UploadRules.MAX_SIZE + 1
            while (left > 0) {
                if (Thread.interrupted()) throw InterruptedException()
                val read = from.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (read < 0) return
                to.write(buffer, 0, read)
                left -= read
            }
        }

        /** The name comes from another app or from the server: one path component without control characters. */
        fun safeName(name: String): String {
            val clean = name.substringAfterLast('/').substringAfterLast('\\').filter { !it.isISOControl() }.trim().trimStart('.')
            if (clean.isEmpty()) return "file"
            // The file system allows 255 bytes; the extension stays.
            val extension = clean.fileExtension().take(16)
            return if (clean.length <= 80) clean else clean.take(80 - extension.length - 1).trimEnd() + if (extension.isEmpty()) "" else ".$extension"
        }

        fun dimensions(file: File): Pair<Int, Int>? {
            val header = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, header)
            return if (header.outWidth > 0 && header.outHeight > 0) header.outWidth to header.outHeight else null
        }
    }
}
