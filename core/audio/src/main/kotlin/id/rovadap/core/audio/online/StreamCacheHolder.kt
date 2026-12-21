package id.rovadap.core.audio.online

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

object StreamCacheHolder {
    @Volatile
    private var cache: SimpleCache? = null

    fun get(context: Context): SimpleCache {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val dir = File(context.cacheDir, "rovadap_stream_cache")
            dir.mkdirs()
            val db = StandaloneDatabaseProvider(context)
            val evictor = LeastRecentlyUsedCacheEvictor(128L * 1024 * 1024)
            val c = SimpleCache(dir, evictor, db)
            cache = c
            return c
        }
    }
}