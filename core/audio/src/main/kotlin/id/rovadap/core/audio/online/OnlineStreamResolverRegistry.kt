package id.rovadap.core.audio.online

/**
 * Resolved stream request metadata passed from :core:online to :core:audio's
 * ResolvingDataSource so the HTTP DataSource sends the exact User-Agent
 * matching the InnerTube client that generated the URL.
 */
data class ResolvedStreamRequest(
    val url: String,
    val userAgent: String,
    val clientKey: String = "",
    val mimeType: String = "",
    val itag: Int = 0,
    val contentLength: Long = -1L
)

/**
 * Abstraction implemented by :core:online to resolve a "rovadap-ytm://" URI
 * into a direct HTTP stream URL and matching request headers. Kept in :core:audio
 * to avoid a circular module dependency (PlaybackService lives here).
 */
interface OnlineStreamResolver {
    fun resolveUrl(videoId: String): String?

    fun resolveRequest(
        videoId: String,
        excludedClients: Set<String> = emptySet()
    ): ResolvedStreamRequest? =
        resolveUrl(videoId)?.let { ResolvedStreamRequest(url = it, userAgent = ONLINE_USER_AGENT) }

    fun invalidate(videoId: String) {}
}

object OnlineStreamResolverRegistry {
    @Volatile
    var instance: OnlineStreamResolver? = null
}
