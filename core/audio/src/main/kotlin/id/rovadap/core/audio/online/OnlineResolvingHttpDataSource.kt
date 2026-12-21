package id.rovadap.core.audio.online

import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Upstream DataSource placed inside CacheDataSource: resolves `rovadap-ytm://<videoId>`
 * via [ResolvingDataSource] only on cache miss, injects the InnerTube client's exact
 * User-Agent + `Connection: keep-alive` into [DataSpec.httpRequestHeaders], and on
 * HTTP 403 invalidates the in-memory stream URL cache and retries with fallback clients.
 */
@UnstableApi
class OnlineResolvingHttpDataSource(
    private val httpDataSourceFactory: DataSource.Factory,
    private val resolverProvider: () -> OnlineStreamResolver? = { OnlineStreamResolverRegistry.instance },
    private val maxAttempts: Int = MAX_ATTEMPTS
) : DataSource {

    private var activeDelegate: DataSource? = null
    private var activeVideoId: String? = null
    private var activeResolver: OnlineStreamResolver? = null
    private val transferListeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners.add(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        // Every open starts from a clean, isolated delegate. A stale delegate from a
        // previous open must never leak into the next stream.
        safeCloseActiveDelegate()
        if (dataSpec.uri.scheme != "rovadap-ytm") {
            val upstream = createHttpDelegate()
            activeDelegate = upstream
            activeVideoId = null
            activeResolver = null
            return upstream.open(dataSpec)
        }

        val videoId = extractVideoId(dataSpec.uri)
        if (videoId.isBlank()) {
            throw IOException("Missing videoId in URI: ${dataSpec.uri}")
        }

        val resolver = resolverProvider()
            ?: throw IOException("OnlineStreamResolver not initialized for $videoId")

        return openWith403Fallback(
            videoId = videoId,
            resolver = resolver,
            maxAttempts = maxAttempts,
            attemptOpen = { resolved ->
                val upstream = createHttpDelegate()
                val resolving = ResolvingDataSource(upstream) { spec ->
                    val mergedHeaders = spec.httpRequestHeaders.toMutableMap().apply {
                        put("User-Agent", resolved.userAgent)
                        put("Connection", "keep-alive")
                    }
                    val builder = spec.buildUpon()
                        .setUri(Uri.parse(resolved.url))
                        .setHttpRequestHeaders(mergedHeaders)
                    if (resolved.contentLength > 0L) {
                        builder.setCustomData(resolved.contentLength)
                    }
                    builder.build()
                }
                try {
                    val len = resolving.open(dataSpec)
                    activeDelegate = resolving
                    activeVideoId = videoId
                    activeResolver = resolver
                    len
                } catch (t: Throwable) {
                    safeClose(resolving)
                    throw t
                }
            },
            isHttp403 = { t ->
                t is HttpDataSource.InvalidResponseCodeException && t.responseCode == 403
            }
        )
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val delegate = activeDelegate ?: return -1
        return try {
            delegate.read(buffer, offset, length)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode == 403) {
                val vid = activeVideoId
                if (!vid.isNullOrBlank()) {
                    activeResolver?.invalidate(vid)
                }
            }
            throw e
        }
    }

    override fun getUri(): Uri? = activeDelegate?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeDelegate?.responseHeaders ?: emptyMap()

    override fun close() {
        val delegate = activeDelegate
        activeDelegate = null
        activeVideoId = null
        activeResolver = null
        if (delegate != null) {
            safeClose(delegate)
        }
    }

    private fun createHttpDelegate(): DataSource {
        val ds = httpDataSourceFactory.createDataSource()
        for (listener in transferListeners) {
            ds.addTransferListener(listener)
        }
        return ds
    }

    private fun safeClose(ds: DataSource) {
        try {
            ds.close()
        } catch (_: Throwable) {
        }
    }

    private fun safeCloseActiveDelegate() {
        val delegate = activeDelegate
        activeDelegate = null
        activeVideoId = null
        activeResolver = null
        if (delegate != null) {
            safeClose(delegate)
        }
    }

    class Factory(
        private val httpDataSourceFactory: DataSource.Factory,
        private val resolverProvider: () -> OnlineStreamResolver? = { OnlineStreamResolverRegistry.instance },
        private val maxAttempts: Int = MAX_ATTEMPTS
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            OnlineResolvingHttpDataSource(httpDataSourceFactory, resolverProvider, maxAttempts)
    }

    companion object {
        private const val TAG = "OnlineHttpDS"
        private const val MAX_ATTEMPTS = 7

        fun extractVideoId(uri: Uri): String {
            return (uri.host ?: uri.path?.trimStart('/') ?: "").trim()
        }

        internal fun <T> openWith403Fallback(
            videoId: String,
            resolver: OnlineStreamResolver,
            maxAttempts: Int = MAX_ATTEMPTS,
            attemptOpen: (ResolvedStreamRequest) -> T,
            isHttp403: (Throwable) -> Boolean
        ): T {
            val excludedClients = mutableSetOf<String>()
            var lastError: Throwable? = null

            for (attempt in 1..maxAttempts.coerceAtLeast(1)) {
                val resolved = resolver.resolveRequest(videoId, excludedClients)
                    ?: throw IOException("Unable to resolve online stream for videoId=$videoId")
                try {
                    safeLogW("open videoId=$videoId client=${resolved.clientKey} itag=${resolved.itag}")
                    return attemptOpen(resolved)
                } catch (t: Throwable) {
                    lastError = t
                    if (isHttp403(t) && attempt < maxAttempts) {
                        safeLogW(
                            "HTTP 403 for videoId=$videoId client=${resolved.clientKey} (attempt $attempt); invalidating cache and retrying"
                        )
                        resolver.invalidate(videoId)
                        if (resolved.clientKey.isNotBlank()) {
                            excludedClients.add(resolved.clientKey)
                        }
                        continue
                    }
                    throw t
                }
            }

            throw (lastError as? IOException) ?: IOException("Failed to open online stream for $videoId", lastError)
        }

        private fun safeLogW(msg: String) {
            try {
                Log.w(TAG, msg)
            } catch (_: Throwable) {
            }
        }
    }
}
