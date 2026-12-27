package com.scroop.app.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Base64
import com.madebyevan.thumbhash.ThumbHash
import com.scroop.app.relay.HttpClientFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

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

    /** Pasting several links at once shouldn't download and decode them all at once. */
    private val fetchSlots = Semaphore(2)

    suspend fun probe(bytes: ByteArray, mimeType: String, cacheDir: File): ProbedMedia =
        withContext(Dispatchers.Default) {
            try {
                when {
                    mimeType.startsWith("image/") -> probeImage(
                        mimeType,
                        exif = { ExifInterface(ByteArrayInputStream(bytes)) },
                        decode = { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }
                    )
                    mimeType.startsWith("video/") -> withTempFile(cacheDir) { file ->
                        file.writeBytes(bytes)
                        probeVideo(file, mimeType)
                    }
                    else -> ProbedMedia(mimeType)
                }
            } catch (_: Exception) {
                ProbedMedia(mimeType)
            }
        }

    /**
     * Downloads [url] and probes it, or returns null if it can't be read or isn't media. The
     * download goes to a file, not memory, and canceling the coroutine stops it.
     */
    suspend fun fetch(url: String, cacheDir: File): ProbedMedia? = fetchSlots.withPermit {
        withContext(Dispatchers.IO) {
            try {
                val call = HttpClientFactory.getImageClient().newCall(Request.Builder().url(url).build())
                call.cancelWithCoroutine { download(call, cacheDir) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun download(call: Call, cacheDir: File): ProbedMedia? = call.execute().use { response ->
        val body = response.body?.takeIf { response.isSuccessful } ?: return null
        val mime = body.contentType()?.let { "${it.type}/${it.subtype}" }
            ?.takeIf { it.startsWith("image/") || it.startsWith("video/") }
            ?: return null
        if (body.contentLength() > MAX_DOWNLOAD_BYTES) return ProbedMedia(mime)
        withTempFile(cacheDir) { file ->
            val complete = body.byteStream().use { input ->
                file.outputStream().use { copyUpTo(input, it, MAX_DOWNLOAD_BYTES) }
            }
            try {
                when {
                    !complete -> ProbedMedia(mime)
                    mime.startsWith("video/") -> probeVideo(file, mime)
                    else -> probeImage(
                        mime,
                        exif = { ExifInterface(file.absolutePath) },
                        decode = { BitmapFactory.decodeFile(file.absolutePath, it) }
                    )
                }
            } catch (_: Exception) {
                ProbedMedia(mime)
            }
        }
    }

    /** Runs blocking [block], stopping this call's network access if the coroutine is canceled. */
    private suspend fun <T> Call.cancelWithCoroutine(block: () -> T): T = coroutineScope {
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                cancel()
            }
        }
        try {
            block()
        } finally {
            watcher.cancel()
        }
    }

    private inline fun <T> withTempFile(cacheDir: File, block: (File) -> T): T {
        val file = File.createTempFile("probe_", null, cacheDir)
        try {
            return block(file)
        } finally {
            file.delete()
        }
    }

    private fun probeImage(
        mimeType: String,
        exif: () -> ExifInterface,
        decode: (BitmapFactory.Options) -> Bitmap?
    ): ProbedMedia {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decode(bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return ProbedMedia(mimeType)

        // Decoding ignores the EXIF orientation that image viewers apply.
        val turn = try {
            exifTurn(exif().getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL))
        } catch (_: Exception) {
            ExifTurn()
        }
        val dim = if (turn.swapsSides) "${height}x$width" else "${width}x$height"

        var sampleSize = 1
        while (maxOf(width, height) / (sampleSize * 2) >= HASH_SIDE) sampleSize *= 2
        val bitmap = decode(BitmapFactory.Options().apply { inSampleSize = sampleSize })
        return withHashes(ProbedMedia(mimeType, dim), bitmap, turn)
    }

    private fun probeVideo(file: File, mimeType: String): ProbedMedia {
        val retriever = MediaMetadataRetriever()
        try {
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
            val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, HASH_SIDE, HASH_SIDE)
            } else {
                retriever.getFrameAtTime(0)
            }
            return withHashes(ProbedMedia(mimeType, dim), frame)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun withHashes(media: ProbedMedia, bitmap: Bitmap?, turn: ExifTurn = ExifTurn()): ProbedMedia {
        if (bitmap == null) return media
        var small = bitmap
        try {
            val scale = minOf(1f, HASH_SIDE.toFloat() / maxOf(bitmap.width, bitmap.height))
            small = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (turn != ExifTurn()) {
                val matrix = Matrix().apply {
                    if (turn.mirrored) postScale(-1f, 1f)
                    postRotate(turn.degrees.toFloat())
                }
                val upright = Bitmap.createBitmap(small, 0, 0, small.width, small.height, matrix, true)
                if (small !== bitmap && small !== upright) small.recycle()
                small = upright
            }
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

/** How to show an image upright: mirrored left to right first if [mirrored], then turned clockwise. */
internal data class ExifTurn(val degrees: Int = 0, val mirrored: Boolean = false) {
    val swapsSides: Boolean get() = degrees % 180 != 0
}

internal fun exifTurn(orientation: Int): ExifTurn = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTurn(0, mirrored = true)
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTurn(180)
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTurn(180, mirrored = true)
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTurn(270, mirrored = true)
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTurn(90)
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTurn(90, mirrored = true)
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTurn(270)
    else -> ExifTurn()
}

/** Copies [input] to [output], or stops and returns false once there's more than [limit] bytes. */
internal fun copyUpTo(input: InputStream, output: OutputStream, limit: Int): Boolean {
    val chunk = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(chunk)
        if (read < 0) return true
        total += read
        // Counted here because a server can omit or misstate the length.
        if (total > limit) return false
        output.write(chunk, 0, read)
    }
}
