package id.rovadap.core.scanner

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.media.MediaMetadataRetriever
import android.util.LruCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Memory-bounded album art loader designed for 2GB RAM devices.
 *
 * Optimizations for smooth scrolling:
 * - Decoded bitmaps are shared per folder+album group so every track of the same
 *   album reuses one extraction instead of reopening the audio file per row.
 * - Three decode buckets (small list thumb, medium card, large player art).
 * - Raw embedded picture bytes are cached to avoid re-reading files for other sizes.
 * - Concurrent file extraction is capped and duplicate requests are de-duplicated.
 */
class AlbumArtCache {

    private val memoryCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val embeddedBytesCache = object : LruCache<String, ByteArray>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    private val missCache = object : LruCache<String, Boolean>(512) {}
    private val noEmbeddedCache = object : LruCache<String, Boolean>(512) {}

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val coverPathCache = ConcurrentHashMap<String, String>()
    private val noCoverFolders = ConcurrentHashMap.newKeySet<String>()
    private val loadPermits = Semaphore(permits = 2)
    private val loaderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val coverNames = listOf(
        "cover.jpg", "cover.jpeg", "cover.png",
        "folder.jpg", "folder.jpeg", "folder.png",
        "front.jpg", "front.png"
    )

    /**
     * Synchronous in-memory lookup so list rows can show cached art without any
     * placeholder flash while scrolling.
     */
    fun peek(filePath: String, maxSizePx: Int = 512, album: String? = null): Bitmap? {
        if (filePath.isBlank()) return null
        return memoryCache.get(cacheKey(filePath, album, bucketFor(maxSizePx)))
    }

    /** Synchronous in-memory lookup for remote thumbnail URLs (RGB_565). */
    fun peekRemoteArt(url: String, maxSizePx: Int = 144): Bitmap? {
        val normalized = normalizeArtworkUrl(url)
        if (normalized.isBlank()) return null
        return memoryCache.get("remote|${bucketFor(maxSizePx)}|$normalized")
    }

    /**
     * Loads and downsamples an HTTP(S) thumbnail as RGB_565 inside the shared
     * 8 MB memory cache with in-flight deduplication.
     */
    suspend fun loadRemoteArt(url: String, maxSizePx: Int = 144): Bitmap? {
        val raw = url.trim()
        val normalized = normalizeArtworkUrl(raw)
        if (normalized.isBlank()) return null
        val bucket = bucketFor(maxSizePx)
        val reqSize = decodeSizeFor(bucket)
        val key = "remote|$bucket|$normalized"
        memoryCache.get(key)?.let { return it }
        if (missCache.get(key) == true) {
            // Still allow a fallback to the original URL below.
        }

        // Try the normalized (upscaled) URL first.
        val normalizedBitmap = loadRemoteArtOnce(normalized, key, bucket, reqSize, useMissCache = true)
        if (normalizedBitmap != null) return normalizedBitmap

        // Fallback: retry with the original URL when upscaling failed.
        if (raw.isNotBlank() && raw != normalized) {
            Log.w("AlbumArtCache", "normalized artwork failed, retrying original URL: $normalized -> $raw")
            val fallbackKey = "remote|$bucket|$raw"
            memoryCache.get(fallbackKey)?.let { return it }
            return loadRemoteArtOnce(raw, fallbackKey, bucket, reqSize, useMissCache = false)
        }
        return null
    }

    private suspend fun loadRemoteArtOnce(
        url: String,
        key: String,
        bucket: String,
        reqSize: Int,
        useMissCache: Boolean
    ): Bitmap? {
        if (useMissCache && missCache.get(key) == true) return null
        memoryCache.get(key)?.let { return it }

        val deferred = CompletableDeferred<Bitmap?>()
        val existing = inFlight.putIfAbsent(key, deferred)
        if (existing != null) return existing.await()

        loaderScope.launch {
            try {
                loadPermits.withPermit {
                    memoryCache.get(key)?.let {
                        deferred.complete(it)
                        return@withPermit
                    }
                    val bytes = fetchRemoteBytes(url)
                    val bitmap = if (bytes != null) {
                        decodeSampledBytes(bytes, reqSize)
                    } else {
                        null
                    }
                    if (bitmap != null) {
                        memoryCache.put(key, bitmap)
                    } else if (useMissCache) {
                        missCache.put(key, true)
                    }
                    deferred.complete(bitmap)
                }
            } catch (t: Throwable) {
                Log.w("AlbumArtCache", "loadRemoteArt failed for $url", t)
                deferred.complete(null)
            } finally {
                inFlight.remove(key, deferred)
            }
        }
        return deferred.await()
    }

    private fun fetchRemoteBytes(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.doInput = true
            conn.connect()
            if (conn.responseCode !in 200..299) {
                Log.w("AlbumArtCache", "HTTP ${conn.responseCode} for $url")
                return null
            }
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_REMOTE_ART_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val MAX_REMOTE_ART_BYTES = 512 * 1024
    }

    suspend fun loadAlbumArt(
        filePath: String,
        maxSizePx: Int = 512,
        album: String? = null
    ): Bitmap? {
        if (filePath.isBlank()) return null
        val bucket = bucketFor(maxSizePx)
        val key = cacheKey(filePath, album, bucket)
        memoryCache.get(key)?.let { return it }
        if (missCache.get(key) == true) return null

        val deferred = CompletableDeferred<Bitmap?>()
        val existing = inFlight.putIfAbsent(key, deferred)
        if (existing != null) return existing.await()

        loaderScope.launch {
            try {
                loadPermits.withPermit {
                    val cached = memoryCache.get(key)
                    if (cached != null) {
                        deferred.complete(cached)
                        return@withPermit
                    }
                    val bitmap = loadUncached(filePath, album, bucket)
                    if (bitmap != null) {
                        memoryCache.put(key, bitmap)
                    } else {
                        missCache.put(key, true)
                    }
                    deferred.complete(bitmap)
                }
            } catch (_: Throwable) {
                deferred.complete(null)
            } finally {
                inFlight.remove(key, deferred)
            }
        }
        return deferred.await()
    }

    /**
     * Screen-off / background trim: drop raw embedded art bytes and shrink the
     * decoded bitmap cache to about 25% so memory stays low during playback.
     */
    fun trimForBackground() {
        embeddedBytesCache.evictAll()
        memoryCache.trimToSize(memoryCache.maxSize() / 4)
    }

    fun clear() {
        memoryCache.evictAll()
        embeddedBytesCache.evictAll()
        missCache.evictAll()
        noEmbeddedCache.evictAll()
        coverPathCache.clear()
        noCoverFolders.clear()
    }

    private fun bucketFor(maxSizePx: Int): String = when {
        maxSizePx <= 160 -> "s"
        maxSizePx <= 420 -> "m"
        else -> "l"
    }

    private fun decodeSizeFor(bucket: String): Int = when (bucket) {
        "s" -> 144
        "m" -> 384
        else -> 512
    }

    private fun cacheKey(filePath: String, album: String?, bucket: String): String =
        "$bucket|${groupKey(filePath, album)}"

    private fun groupKey(filePath: String, album: String?): String {
        val folder = File(filePath).parent.orEmpty()
        val albumPart = album?.trim()?.lowercase(Locale.US).orEmpty()
        return if (albumPart.isNotEmpty()) "$folder|$albumPart" else filePath
    }

    private fun loadUncached(filePath: String, album: String?, bucket: String): Bitmap? {
        val reqSize = decodeSizeFor(bucket)
        val group = groupKey(filePath, album)
        val bytesKey = "bytes|$group"

        var embedded = embeddedBytesCache.get(bytesKey)
        if (embedded == null && noEmbeddedCache.get(bytesKey) != true) {
            embedded = extractEmbeddedArt(filePath)
            if (embedded != null) {
                embeddedBytesCache.put(bytesKey, embedded)
            } else {
                noEmbeddedCache.put(bytesKey, true)
            }
        }
        if (embedded != null) {
            return decodeSampledBytes(embedded, reqSize)
        }
        return loadFolderCover(File(filePath).parentFile, reqSize)
    }

    private fun extractEmbeddedArt(filePath: String): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(filePath)
            retriever.embeddedPicture
        } catch (_: Throwable) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun findFolderCover(folder: File?): File? {
        if (folder == null || !folder.isDirectory) return null
        val folderPath = folder.absolutePath
        coverPathCache[folderPath]?.let { return File(it) }
        if (noCoverFolders.contains(folderPath)) return null
        val files = folder.listFiles() ?: return null
        val coverFile = files.firstOrNull { file ->
            file.isFile && coverNames.any { it.equals(file.name, ignoreCase = true) }
        }
        return if (coverFile != null) {
            coverPathCache[folderPath] = coverFile.absolutePath
            coverFile
        } else {
            noCoverFolders.add(folderPath)
            null
        }
    }

    private fun loadFolderCover(folder: File?, reqSize: Int): Bitmap? {
        val coverFile = findFolderCover(folder) ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(coverFile.absolutePath, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqSize)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(coverFile.absolutePath, opts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeSampledBytes(bytes: ByteArray, reqSize: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqSize)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (t: Throwable) {
            Log.w("AlbumArtCache", "decode failed", t)
            null
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqSize: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var inSampleSize = 1
        val maxDim = maxOf(width, height)
        while (maxDim / inSampleSize > reqSize) {
            inSampleSize *= 2
        }
        return inSampleSize
    }
}
