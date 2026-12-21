package id.rovadap.core.online

/**
 * Small in-memory LRU + TTL cache for YouTube Music WEB_REMIX browse responses
 * (Home shelves per category tab, Album detail, Artist detail). Capacity is capped
 * to a few pages so 2 GB devices stay light and tab/back navigation is instant.
 */
class OnlineBrowseRepository(
    private val client: InnertubeClient = InnertubeClient(),
    private val maxEntries: Int = 12,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val homeFetcher: (String?) -> OnlineHomeResult = { client.fetchHomeShelves(it) },
    private val albumFetcher: (String) -> OnlineAlbumDetail? = { client.fetchAlbumDetail(it) },
    private val artistFetcher: (String) -> OnlineArtistDetail? = { client.fetchArtistDetail(it) },
    private val newReleasesFetcher: () -> OnlineHomeResult = { client.fetchNewReleases() },
    private val chartsFetcher: () -> OnlineHomeResult = { client.fetchCharts() },
    private val likedPlaylistsFetcher: () -> OnlineHomeResult = { client.fetchLikedPlaylists() }
) {

    private data class Entry(val value: Any, val fetchedAt: Long)

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean {
            return size > maxEntries
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> cached(key: String): T? {
        val entry = synchronized(lock) { cache[key] } ?: return null
        if (nowMs() - entry.fetchedAt > ttlMs) {
            synchronized(lock) { cache.remove(key) }
            return null
        }
        return entry.value as T
    }

    private fun <T> store(key: String, value: T) {
        synchronized(lock) { cache[key] = Entry(value as Any, nowMs()) }
    }

    fun cachedHome(category: String = CATEGORY_HOME): OnlineHomeResult? = cached(homeKey(category))
    fun cachedAlbum(browseId: String): OnlineAlbumDetail? = cached("album|$browseId")
    fun cachedArtist(browseId: String): OnlineArtistDetail? = cached("artist|$browseId")

    /**
     * Fetches (or reuses cached) shelves for one Home category tab.
     * Categories: [CATEGORY_HOME], [CATEGORY_NEW_RELEASES], [CATEGORY_CHARTS].
     */
    fun home(forceRefresh: Boolean = false, category: String = CATEGORY_HOME): OnlineHomeResult {
        if (!forceRefresh) cachedHome(category)?.let { return it }
        val fetched = when (category) {
            CATEGORY_NEW_RELEASES -> newReleasesFetcher()
            CATEGORY_CHARTS -> chartsFetcher()
            CATEGORY_LIBRARY -> likedPlaylistsFetcher()
            else -> homeFetcher(null)
        }
        if (fetched.shelves.isNotEmpty()) store(homeKey(category), fetched)
        return fetched
    }

    fun album(browseId: String, forceRefresh: Boolean = false): OnlineAlbumDetail? {
        if (browseId.isBlank()) return null
        val key = "album|$browseId"
        if (!forceRefresh) cached<OnlineAlbumDetail>(key)?.let { return it }
        val fetched = albumFetcher(browseId) ?: return cached(key)
        store(key, fetched)
        return fetched
    }

    fun artist(browseId: String, forceRefresh: Boolean = false): OnlineArtistDetail? {
        if (browseId.isBlank()) return null
        val key = "artist|$browseId"
        if (!forceRefresh) cached<OnlineArtistDetail>(key)?.let { return it }
        val fetched = artistFetcher(browseId) ?: return cached(key)
        store(key, fetched)
        return fetched
    }

    fun clear() {
        synchronized(lock) { cache.clear() }
    }

    companion object {
        const val DEFAULT_TTL_MS = 15 * 60 * 1000L
        const val CATEGORY_HOME = "FEmusic_home"
        const val CATEGORY_NEW_RELEASES = "FEmusic_new_releases"
        const val CATEGORY_CHARTS = "FEmusic_charts"
        const val CATEGORY_LIBRARY = "FEmusic_liked_playlists"

        private fun homeKey(category: String): String = "home|$category"
    }
}
