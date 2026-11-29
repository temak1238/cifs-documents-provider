package com.wa2c.android.cifsdocumentsprovider.data.storage.manager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import com.wa2c.android.cifsdocumentsprovider.common.utils.logD
import com.wa2c.android.cifsdocumentsprovider.common.utils.logE
import com.wa2c.android.cifsdocumentsprovider.common.values.BUFFER_SIZE
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

/**
 * Persistent disk cache for thumbnails (fork addition).
 *
 * Thumbnails are stored as small JPEG files in the app cache directory.
 * The key contains connection, path, size and modification time,
 * so a changed remote file automatically gets a new entry.
 */
@Singleton
class ThumbnailCacheManager @Inject internal constructor(
    @ApplicationContext private val context: Context,
) {

    private val cacheDir: File by lazy {
        File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
    }

    /** Locks per key so the same thumbnail is not generated twice in parallel. */
    private val keyLocks = ConcurrentHashMap<String, Mutex>()

    @Volatile
    private var writesSinceTrim = 0

    /** Build the cache key. */
    fun createKey(connectionId: String, uri: String, size: Long, lastModified: Long): String {
        val text = "$connectionId|$uri|$size|$lastModified|$THUMBNAIL_SIZE"
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** True if a thumbnail (or the "no thumbnail" marker) is cached. */
    fun contains(key: String): Boolean {
        val file = fileOf(key)
        return (file.isFile && file.length() > 0L) || noneMarkerOf(key).exists()
    }

    /** Open a cached thumbnail, or null if not cached. */
    fun open(key: String): ParcelFileDescriptor? {
        val file = fileOf(key)
        if (!file.isFile || file.length() == 0L) return null
        file.setLastModified(System.currentTimeMillis()) // LRU
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /**
     * Get the cached thumbnail or create it.
     * @param readSource Writes the original file into the given temp file.
     */
    suspend fun getOrCreateImage(key: String, readSource: suspend (File) -> Unit): ParcelFileDescriptor? {
        return getOrCreate(key) { target ->
            val temp = File(cacheDir, "$key.src")
            try {
                readSource(temp)
                val bitmap = decodeImageFile(temp) ?: return@getOrCreate false
                writeJpeg(bitmap, target)
            } finally {
                temp.delete()
            }
        }
    }

    /**
     * Get the cached thumbnail or create it from audio/video media.
     */
    suspend fun getOrCreateMedia(key: String, isVideo: Boolean, openSource: suspend () -> ParcelFileDescriptor): ParcelFileDescriptor? {
        return getOrCreate(key) { target ->
            val source = openSource()
            val bitmap = source.use { fd ->
                MediaMetadataRetriever().use { mmr ->
                    mmr.setDataSource(fd.fileDescriptor)
                    val picture = mmr.embeddedPicture
                    when {
                        picture != null -> decodeImageBytes(picture)
                        isVideo -> mmr.getFrameAtTime(-1)?.let { scale(it) }
                        else -> null
                    }
                }
            } ?: return@getOrCreate false
            writeJpeg(bitmap, target)
        }
    }

    private suspend fun getOrCreate(key: String, create: suspend (File) -> Boolean): ParcelFileDescriptor? {
        open(key)?.let {
            logD("Thumbnail cache hit: $key")
            return it
        }
        if (noneMarkerOf(key).exists()) return null // known: no thumbnail available
        val lock = keyLocks.getOrPut(key) { Mutex() }
        try {
            return lock.withLock {
                withContext(Dispatchers.IO) {
                    open(key)?.let { return@withContext it }
                    if (noneMarkerOf(key).exists()) return@withContext null
                    val target = fileOf(key)
                    val part = File(cacheDir, "$key.part")
                    try {
                        if (!create(part)) {
                            // Source was read but has no usable picture: remember it
                            noneMarkerOf(key).createNewFile()
                            return@withContext null
                        }
                        if (!part.renameTo(target)) return@withContext null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logE(e)
                        return@withContext null
                    } finally {
                        part.delete()
                    }
                    logD("Thumbnail cached: $key (${target.length()} bytes)")
                    if (++writesSinceTrim >= TRIM_INTERVAL) {
                        writesSinceTrim = 0
                        trim()
                    }
                    open(key)
                }
            }
        } finally {
            keyLocks.remove(key, lock)
        }
    }

    /** Total cache size in bytes. */
    fun size(): Long = cacheDir.listFiles()?.sumOf { it.length() } ?: 0L

    /** Delete all cached thumbnails. */
    fun clear() {
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    /** Remove the least recently used entries until the cache is below the limit. */
    fun trim(maxBytes: Long = MAX_CACHE_BYTES) {
        val files = cacheDir.listFiles()?.filter {
            it.isFile && !it.name.endsWith(".src") && !it.name.endsWith(".part") // skip work in progress
        } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        val target = maxBytes * 9 / 10
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= target) break
            val length = file.length()
            if (file.delete()) total -= length
        }
    }

    private fun fileOf(key: String) = File(cacheDir, key + EXTENSION)

    private fun noneMarkerOf(key: String) = File(cacheDir, "$key.none")

    private fun decodeImageFile(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        FileInputStream(file).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
        }
        val decoded = FileInputStream(file).use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val orientation = runCatching {
            ExifInterface(file).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        return scale(decoded, orientation)
    }

    private fun decodeImageBytes(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.let { scale(it) }
    }

    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (max(width, height) / (sample * 2) >= THUMBNAIL_SIZE) sample *= 2
        return sample
    }

    /** Scale to THUMBNAIL_SIZE (long side) and apply EXIF orientation. */
    private fun scale(source: Bitmap, orientation: Int = ExifInterface.ORIENTATION_NORMAL): Bitmap {
        val matrix = Matrix()
        val longSide = max(source.width, source.height)
        if (longSide > THUMBNAIL_SIZE) {
            val factor = THUMBNAIL_SIZE.toFloat() / longSide
            matrix.postScale(factor, factor)
        }
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
        }
        if (matrix.isIdentity) return source
        val result = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (result !== source) source.recycle()
        return result
    }

    private fun writeJpeg(bitmap: Bitmap, target: File): Boolean {
        return try {
            FileOutputStream(target).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        private const val CACHE_DIR_NAME = "thumbnails"
        private const val EXTENSION = ".jpg"
        /** Long side of the cached thumbnail in pixels. */
        const val THUMBNAIL_SIZE = 512
        private const val JPEG_QUALITY = 80
        /** Maximum cache size. */
        const val MAX_CACHE_BYTES = 200L * 1024 * 1024
        private const val TRIM_INTERVAL = 50

        /** Copy a file descriptor into a file. */
        fun copyTo(fd: ParcelFileDescriptor, file: File) {
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                FileOutputStream(file).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        }
    }
}
