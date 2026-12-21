package id.rovadap.core.online

import java.util.concurrent.ConcurrentHashMap

data class ResolvedStream(
    val url: String,
    val mimeType: String,
    val bitrateKbps: Int,
    val itag: Int,
    val expiresAtMs: Long,
    val userAgent: String = "",
    val clientKey: String = "",
    val contentLength: Long = -1L
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs >= expiresAtMs
}

/**
 * Holds resolved stream URLs in memory with an expiry time so seek/replay is instant.
 * Selection logic: itag 251 (Opus ~160) -> itag 140 (M4A AAC ~128) -> highest bitrate audio.
 */
class OnlineStreamResolver {

    private val cache = ConcurrentHashMap<String, ResolvedStream>()

    fun cached(videoId: String, nowMs: Long = System.currentTimeMillis()): ResolvedStream? {
        val entry = cache[videoId] ?: return null
        if (entry.isExpired(nowMs)) {
            cache.remove(videoId, entry)
            return null
        }
        return entry
    }

    fun store(videoId: String, stream: ResolvedStream) {
        cache[videoId] = stream
    }

    fun invalidate(videoId: String) {
        cache.remove(videoId)
    }

    fun clear() {
        cache.clear()
    }

    companion object {
        /**
         * Pure selection: returns the best audio-only format descriptor.
         * Input is a list of candidate maps with keys: itag(Int), mimeType(String), bitrate(Int), url(String).
         */
        fun selectBest(candidates: List<Map<String, Any?>>): Map<String, Any?>? {
            if (candidates.isEmpty()) return null
            // Prefer itag 251 then 140
            candidates.firstOrNull { (it["itag"] as? Int) == 251 }?.let { return it }
            candidates.firstOrNull { (it["itag"] as? Int) == 140 }?.let { return it }
            // Fallback: highest bitrate audio-only
            return candidates.maxByOrNull { (it["bitrate"] as? Int) ?: 0 }
        }

        fun expiryFromNow(ttlMs: Long = 4 * 60 * 60 * 1000L, nowMs: Long = System.currentTimeMillis()): Long =
            nowMs + ttlMs
    }
}
