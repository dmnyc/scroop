package com.scroop.app.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Base64
import com.madebyevan.thumbhash.ThumbHash
import com.scroop.app.relay.HttpClientFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File

/** What an `imeta` tag says about a file besides its URL and description. */
data class ProbedMedia(
    val mimeType: String,
    /** "WxH", as NIP-92 `dim` spells it. */
    val dim: String? = null,
    val thumbhash: String? = null,
    val blurhash: String? = null
)

/** Reads the size and placeholder hashes of images and videos. Anything unreadable is left null. */
object MediaProbe {
    /** Longest side the hashes are computed from. ThumbHash accepts no more than this. */
    private const val HASH_SIDE = 100
    private const val MAX_DOWNLOAD_BYTES = 32 * 1024 * 1024

    suspend fun probe(bytes: ByteArray, mimeType: String, cacheDir: File): ProbedMedia =
        withContext(Dispatchers.Default) {
            try {
                when {
                    mimeType.startsWith("image/") -> probeImage(bytes, mimeType)
                    mimeType.startsWith("video/") -> probeVideo(bytes, mimeType, cacheDir)
                    else -> ProbedMedia(mimeType)
                }
            } catch (_: Exception) {
                ProbedMedia(mimeType)
            }
        }

    /** Downloads [url] and probes it, or returns null if it can't be read or isn't media. */
    suspend fun fetch(url: String, cacheDir: File): ProbedMedia? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(url).build()
            HttpClientFactory.getImageClient().newCall(request).execute().use { response ->
                val body = response.body?.takeIf { response.isSuccessful } ?: return@use null
                val mime = body.contentType()?.let { "${it.type}/${it.subtype}" }
                    ?.takeIf { it.startsWith("image/") || it.startsWith("video/") }
                    ?: return@use null
                val bytes = body.byteStream().use { input ->
                    // Counted here because a server can omit or misstate the length.
                    val out = ByteArrayOutputStream()
                    val chunk = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(chunk)
                        if (read < 0) break
                        out.write(chunk, 0, read)
                        if (out.size() > MAX_DOWNLOAD_BYTES) return@use null
                    }
                    out.toByteArray()
                }
                if (bytes == null) ProbedMedia(mime) else probe(bytes, mime, cacheDir)
            }
        } catch (_: java.io.IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun probeImage(bytes: ByteArray, mimeType: String): ProbedMedia {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return ProbedMedia(mimeType)

        var sampleSize = 1
        while (maxOf(width, height) / (sampleSize * 2) >= HASH_SIDE) sampleSize *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return withHashes(ProbedMedia(mimeType, "${width}x$height"), bitmap)
    }

    private fun probeVideo(bytes: ByteArray, mimeType: String, cacheDir: File): ProbedMedia {
        val file = File.createTempFile("probe_", null, cacheDir)
        val retriever = MediaMetadataRetriever()
        try {
            file.writeBytes(bytes)
            retriever.setDataSource(file.absolutePath)
            fun read(key: Int) = retriever.extractMetadata(key)?.toIntOrNull() ?: 0
            val width = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            // Phones record portrait video as rotated landscape. Players and the frame below
            // apply the rotation, so the size has to as well.
            val sideways = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
            val dim = when {
                width <= 0 || height <= 0 -> null
                sideways -> "${height}x$width"
                else -> "${width}x$height"
            }
            return withHashes(ProbedMedia(mimeType, dim), retriever.getFrameAtTime(0))
        } finally {
            retriever.release()
            file.delete()
        }
    }

    private fun withHashes(media: ProbedMedia, bitmap: Bitmap?): ProbedMedia {
        if (bitmap == null) return media
        val scale = minOf(1f, HASH_SIDE.toFloat() / maxOf(bitmap.width, bitmap.height))
        val small = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true
        )
        try {
            val width = small.width
            val height = small.height
            val pixels = IntArray(width * height)
            small.getPixels(pixels, 0, width, 0, 0, width, height)
            val rgba = ByteArray(pixels.size * 4)
            pixels.forEachIndexed { i, pixel ->
                rgba[i * 4] = (pixel shr 16).toByte()
                rgba[i * 4 + 1] = (pixel shr 8).toByte()
                rgba[i * 4 + 2] = pixel.toByte()
                rgba[i * 4 + 3] = (pixel ushr 24).toByte()
            }
            return media.copy(
                thumbhash = Base64.encodeToString(ThumbHash.rgbaToThumbHash(width, height, rgba), Base64.NO_WRAP),
                blurhash = BlurHashEncoder.encode(pixels, width, height)
            )
        } finally {
            if (small !== bitmap) small.recycle()
            bitmap.recycle()
        }
    }
}
