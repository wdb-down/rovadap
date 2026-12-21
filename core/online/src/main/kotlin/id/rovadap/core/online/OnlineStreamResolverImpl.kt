package id.rovadap.core.online

import id.rovadap.core.audio.online.ONLINE_USER_AGENT
import id.rovadap.core.audio.online.OnlineStreamResolver as AudioOnlineStreamResolver
import id.rovadap.core.audio.online.ResolvedStreamRequest

class OnlineStreamResolverImpl(
    private val client: InnertubeClient = InnertubeClient(),
    private val cache: OnlineStreamResolver = OnlineStreamResolver()
) : AudioOnlineStreamResolver {

    override fun resolveUrl(videoId: String): String? =
        resolveRequest(videoId)?.url

    override fun resolveRequest(
        videoId: String,
        excludedClients: Set<String>
    ): ResolvedStreamRequest? {
        cache.cached(videoId)?.let { entry ->
            if (entry.clientKey !in excludedClients) {
                return entry.toRequest()
            }
            cache.invalidate(videoId)
        }
        return try {
            val resolved = client.resolveStream(videoId, excludedClients) ?: return null
            cache.store(videoId, resolved)
            resolved.toRequest()
        } catch (_: Throwable) {
            null
        }
    }

    override fun invalidate(videoId: String) {
        cache.invalidate(videoId)
    }

    private fun ResolvedStream.toRequest(): ResolvedStreamRequest =
        ResolvedStreamRequest(
            url = url,
            userAgent = userAgent.ifBlank { ONLINE_USER_AGENT },
            clientKey = clientKey,
            mimeType = mimeType,
            itag = itag,
            contentLength = contentLength
        )
}
