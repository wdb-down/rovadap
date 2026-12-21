package id.rovadap.player.ui.online

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Lightweight online thumbnail loader for 2 GB devices.
 * - Fixed 3-thread background pool (no unbounded coroutine fan-out).
 * - Decodes RGB_565 with max 96 px (Mix rows) or 160 px (cards).
 * - Small in-memory LRU + disk LRU in cacheDir/thumbs capped to 16 MB.
 * - Callbacks always run on the main thread; requests can be cancelled on recycle.
 */
class OnlineThumbnailLoader(context: Context) {

    private val cacheDir = File(context.applicationContext.cacheDir, "thumbs")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(MAX_THREADS) { runnable ->
        Thread(runnable, "rova-thumb").apply { isDaemon = true }
    }

    private val memoryCache = object : LruCache<String, Bitmap>(MEMORY_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    class Request internal constructor(internal val key: String) {
        @Volatile
        internal var cancelled: Boolean = false
        internal var future: Future<*>? = null

        fun cancel() {
            cancelled = true
            future?.cancel(true)
        }
    }

    /**
     * Loads [url] sized to at most [maxSizePx] (clamped to 96 or 160).
     * Returns a [Request] that can be cancelled, or null for a blank URL or
     * immediate memory-cache hit (callback is then already invoked).
     */
    fun load(url: String, maxSizePx: Int, callback: (Bitmap?) -> Unit): Request? {
        val clean = normalize(url)
        if (clean.isBlank()) return null
        val size = if (maxSizePx <= SMALL_SIZE) SMALL_SIZE else CARD_SIZE
        val key = "$size|$clean"
        memoryCache.get(key)?.let { cached ->
            callback(cached)
            return null
        }
        val request = Request(key)
        request.future = executor.submit {
            if (request.cancelled) return@submit
            val bitmap = loadBlocking(clean, size, key)
            if (request.cancelled) return@submit
            mainHandler.post {
                if (!request.cancelled) callback(bitmap)
            }
        }
        return request
    }

    fun clearMemory() {
        memoryCache.evictAll()
    }

    private fun loadBlocking(url: String, size: Int, key: String): Bitmap? {
        memoryCache.get(key)?.let { return it }
        val file = diskFileFor(url, size)
        val bytes = readDisk(file) ?: fetchNetwork(url)?.also { data ->
            writeDisk(file, data)
            trimDisk()
        }
        if (bytes == null || bytes.isEmpty()) return null
        val bitmap = decodeSampled(bytes, size) ?: return null
        memoryCache.put(key, bitmap)
        return bitmap
    }

    private fun normalize(url: String): String {
        val u = url.trim()
        return if (u.startsWith("//")) "https:$u" else u
    }

    private fun diskFileFor(url: String, size: Int): File = File(cacheDir, sha1("$size|$url") + ".thumb")

    private fun readDisk(file: File): ByteArray? {
        return try {
            if (!file.isFile || file.length() <= 0L || file.length() > MAX_BYTES) return null
            val bytes = file.readBytes()
            file.setLastModified(System.currentTimeMillis())
            bytes
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeDisk(file: File, data: ByteArray) {
        try {
            synchronized(diskLock) {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val tmp = File(cacheDir, file.name + ".tmp")
                tmp.writeBytes(data)
                if (!tmp.renameTo(file)) {
                    file.writeBytes(data)
                    tmp.delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun trimDisk() {
        try {
            synchronized(diskLock) {
                val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".thumb") } ?: return
                var total = 0L
                for (f in files) total += f.length()
                if (total <= MAX_DISK_BYTES) return
                val sorted = files.sortedBy { it.lastModified() }
                for (f in sorted) {
                    if (total <= MAX_DISK_BYTES) break
                    val len = f.length()
                    if (f.delete()) total -= len
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun fetchNetwork(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            conn.doInput = true
            conn.connect()
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES) return null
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

    private fun decodeSampled(bytes: ByteArray, maxSizePx: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxDim / sample > maxSizePx) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun sha1(input: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-1")
            .digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    companion object {
        const val SMALL_SIZE = 96
        const val CARD_SIZE = 160
        private const val MAX_THREADS = 3
        private const val MAX_BYTES = 512 * 1024
        private const val MEMORY_CACHE_BYTES = 4 * 1024 * 1024
        private const val MAX_DISK_BYTES = 16L * 1024L * 1024L
        private val diskLock = Any()
    }
}
