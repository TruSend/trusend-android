@file:SuppressLint("ExifInterface") // the system one is enough, see `orientation`

package ai.trusend.sdk.chat

import ai.trusend.sdk.api.PublicApi
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.LruCache
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.Request

/**
 * Pictures by address. The address and the bytes come from the conversation, so neither is trusted: a file is limited in
 * size, a picture in pixels, and it is decoded already scaled down. Otherwise one picture made for the purpose would
 * take the host app down every time the conversation opens.
 */
internal object Images {
    /** What the own viewer shows. */
    private val EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")

    /** A phone photo is 12 to 48 megapixels and a few megabytes. */
    private const val MAX_BYTES = 32L shl 20
    private const val MAX_PIXELS = 100_000_000L

    /** The longest side kept in memory, in pixels: more than any tile on any screen. */
    private const val SIDE = 2048

    /** Nothing on disk and no cookies: the conversation's photos live in memory until the visitor changes. */
    val client by lazy { PublicApi.client().newBuilder().followRedirects(true).followSslRedirects(true).callTimeout(60, TimeUnit.SECONDS).build() }
    private val memory = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).coerceAtMost(64L shl 20).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    /** Grows on [clear]: a picture that was on its way for the previous visitor is not kept. */
    @Volatile
    private var generation = 0

    /** Whether the own viewer opens it; the rest goes to other apps. */
    fun shows(file: File): Boolean = file.extension.lowercase() in EXTENSIONS && file.length() <= MAX_BYTES

    fun cached(url: String): Bitmap? = memory.get(url)

    fun clear() {
        generation += 1
        memory.evictAll()
    }

    /** @param url a web address, or `file:` for a picture the visitor has just chosen. */
    suspend fun load(url: String): Bitmap? {
        cached(url)?.let { return it }
        val started = generation
        val picture = runInterruptible(Dispatchers.IO) {
            try {
                (if (url.startsWith("file:")) File(url.removePrefix("file:")).takeIf { it.length() <= MAX_BYTES }?.readBytes() else download(url))?.let { decode(it, SIDE) }
            } catch (_: IOException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        } ?: return null
        if (started == generation) memory.put(url, picture)
        return picture
    }

    private fun download(url: String): ByteArray? = client.newCall(Request.Builder().url(url).build()).execute().use { response ->
        val source = response.body.source()
        if (!response.isSuccessful || source.request(MAX_BYTES + 1)) null else source.readByteArray()
    }

    /** Scaled down to at most [side] and turned the way the camera held it. `null` if this is not a picture or too large. */
    fun decode(data: ByteArray, side: Int): Bitmap? {
        val header = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, header)
        val (width, height) = header.outWidth to header.outHeight
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS) return null
        // Powers of two are what the decoder can do on its own; the rest is a scale of the result.
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= side) sample *= 2
        val raw = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val scale = minOf(1f, side.toFloat() / maxOf(raw.width, raw.height))
        val turn = Matrix().apply { postScale(scale, scale) }
        when (orientation(data)) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> turn.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> turn.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> turn.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> turn.apply { postRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> turn.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> turn.apply { postRotate(270f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> turn.postRotate(270f)
        }
        return if (turn.isIdentity) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, turn, true)
    }

    /** The system parser is enough: only the orientation is read, and the photo is written anew without the rest. */
    private fun orientation(data: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(data)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL // the system parser throws not only IOException on damaged data
    }
}
