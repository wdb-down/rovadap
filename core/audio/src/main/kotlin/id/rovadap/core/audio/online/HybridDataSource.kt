package id.rovadap.core.audio.online

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource

/**
 * Routes online schemes (rovadap-ytm://, http://, https://) through CacheDataSource
 * (which wraps ResolvingDataSource + HttpDataSource so SimpleCache keys by customCacheKey
 * before any network resolution), and local file/content URIs through DefaultDataSource.
 */
@UnstableApi
class HybridDataSource(
    private val cacheDataSource: CacheDataSource,
    private val localDataSource: DefaultDataSource
) : DataSource {

    private var delegate: DataSource = localDataSource

    override fun open(dataSpec: DataSpec): Long {
        val scheme = dataSpec.uri.scheme
        delegate = if (isOnlineScheme(scheme)) {
            cacheDataSource
        } else {
            localDataSource
        }
        return delegate.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate.read(buffer, offset, length)

    override fun getUri() = delegate.uri

    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

    override fun close() = delegate.close()

    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
        cacheDataSource.addTransferListener(transferListener)
        localDataSource.addTransferListener(transferListener)
    }

    companion object {
        fun isOnlineScheme(scheme: String?): Boolean =
            scheme == "rovadap-ytm" || scheme == "http" || scheme == "https"
    }

    class Factory(
        private val context: Context,
        private val cacheDataSourceFactory: CacheDataSource.Factory
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            val cacheDs = cacheDataSourceFactory.createDataSource()
            val localDs = DefaultDataSource.Factory(context).createDataSource()
            return HybridDataSource(cacheDs as CacheDataSource, localDs as DefaultDataSource)
        }
    }
}
