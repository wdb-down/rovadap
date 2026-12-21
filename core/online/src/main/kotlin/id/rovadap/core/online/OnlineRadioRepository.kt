package id.rovadap.core.online

/**
 * Fetches YouTube Music radio / automix tracks for a seed video.
 * Includes:
 * - single-flight guard per seed (anti double-fetch)
 * - small LRU cache with TTL (max 6 seeds)
 * - dedupe against seed and existing queue videoIds
 */
class OnlineRadioRepository(
    private val client: InnertubeClient = InnertubeClient(),
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxCachedSeeds: Int = 6,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val fetcher: (String, Set<String>, Int) -> List<OnlineTrack> = { seed, existing, limit ->
        client.fetchRadioTracks(seed, existing, limit)
    }
) {

    private val lock = Any()
    private val inFlight = mutableSetOf<String>()
    private val cache = object : LinkedHashMap<String, Pair<List<OnlineTrack>, Long>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<List<OnlineTrack>, Long>>?): Boolean {
            return size > maxCachedSeeds
        }
    }

    fun isInFlight(seedVideoId: String): Boolean = synchronized(lock) { seedVideoId in inFlight }

    fun fetchRadioTracks(
        seedVideoId: String,
        existingVideoIds: Set<String> = emptySet(),
        limit: Int = DEFAULT_LIMIT
    ): List<OnlineTrack> {
        val seed = seedVideoId.trim()
        if (seed.isBlank()) return emptyList()
        val cap = limit.coerceIn(1, MAX_LIMIT)

        synchronized(lock) {
            if (!inFlight.add(seed)) return emptyList()
        }
        try {
            val raw = cachedOrFetch(seed, cap)
            val seen = mutableSetOf<String>()
            val result = mutableListOf<OnlineTrack>()
            for (track in raw) {
                if (result.size >= cap) break
                if (track.videoId.isBlank() || track.videoId == seed) continue
                if (track.videoId in existingVideoIds) continue
                if (seen.add(track.videoId)) result.add(track)
            }
            return result
        } finally {
            synchronized(lock) { inFlight.remove(seed) }
        }
    }

    private fun cachedOrFetch(seed: String, cap: Int): List<OnlineTrack> {
        val cached = synchronized(lock) {
            cache[seed]?.takeIf { nowMs() - it.second <= ttlMs }?.first
        }
        if (cached != null) return cached
        val fetched = try {
            fetcher(seed, emptySet(), cap)
        } catch (_: Throwable) {
            emptyList()
        }
        if (fetched.isNotEmpty()) {
            synchronized(lock) { cache[seed] = fetched to nowMs() }
        }
        return fetched
    }

    fun clear() {
        synchronized(lock) {
            cache.clear()
            inFlight.clear()
        }
    }

    companion object {
        const val DEFAULT_LIMIT = 20
        const val MAX_LIMIT = 20
        const val DEFAULT_TTL_MS = 10 * 60 * 1000L
    }
}
