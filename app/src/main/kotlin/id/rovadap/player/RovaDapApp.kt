package id.rovadap.player

import android.app.Application
import id.rovadap.core.audio.controller.PlayerRepository
import id.rovadap.core.dap.DapRootOptimizer
import id.rovadap.core.dap.DapSettingsRepository
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.audio.online.OnlineRadioProvider
import id.rovadap.core.audio.online.OnlineRadioRegistry
import id.rovadap.core.audio.online.OnlineStreamResolverRegistry
import id.rovadap.core.online.OnlineBrowseRepository
import id.rovadap.core.online.OnlineRadioRepository
import id.rovadap.core.online.OnlineStreamResolverImpl
import id.rovadap.core.online.YouTubeAuthSession
import id.rovadap.player.ui.online.OnlineThumbnailLoader
import id.rovadap.player.ui.online.YouTubeAuthStore
import id.rovadap.player.update.AppUpdateInstaller
import id.rovadap.core.scanner.AlbumArtCache
import id.rovadap.core.scanner.AudioFileHeaderParser
import id.rovadap.core.scanner.LibraryTracksLoader
import id.rovadap.core.scanner.LocalFolderScanner
import id.rovadap.core.scanner.PlaylistRepository
import id.rovadap.core.scanner.StorageRootsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lightweight Application container without DI framework reflection overhead.
 */
class RovaDapApp : Application() {

    lateinit var playerRepository: PlayerRepository
        private set
    lateinit var folderScanner: LocalFolderScanner
        private set
    lateinit var storageRootsProvider: StorageRootsProvider
        private set
    lateinit var albumArtCache: AlbumArtCache
        private set
    lateinit var playlistRepository: PlaylistRepository
        private set
    lateinit var dapSettingsRepository: DapSettingsRepository
        private set
    lateinit var dapRootOptimizer: DapRootOptimizer
        private set
    lateinit var onlineBrowseRepository: OnlineBrowseRepository
        private set
    lateinit var onlineRadioRepository: OnlineRadioRepository
        private set
    lateinit var youTubeAuthStore: YouTubeAuthStore
        private set
    lateinit var onlineThumbnailLoader: OnlineThumbnailLoader
        private set

    private val libraryLoadMutex = Mutex()
    @Volatile
    private var cachedLibraryTracks: List<AudioTrackItem>? = null

    /**
     * Shared in-memory library cache so DAP Mode library/drawer and menus open
     * instantly instead of re-scanning MediaStore each time.
     */
    suspend fun loadAllLibraryTracks(): List<AudioTrackItem> {
        cachedLibraryTracks?.let { return it }
        return libraryLoadMutex.withLock {
            cachedLibraryTracks?.let { return@withLock it }
            val loaded = LibraryTracksLoader.loadAllTracks(
                context = this,
                storageRootsProvider = storageRootsProvider,
                folderScanner = folderScanner
            )
            cachedLibraryTracks = loaded
            loaded
        }
    }

    fun invalidateLibraryCache() {
        cachedLibraryTracks = null
    }

    override fun onCreate() {
        super.onCreate()
        AppUpdateInstaller.cleanupUpdateCache(this)
        playerRepository = PlayerRepository(this) { track ->
            withContext(Dispatchers.IO) {
                AudioFileHeaderParser.enrichTrackForPlayback(track)
            }
        }
        folderScanner = LocalFolderScanner(this)
        storageRootsProvider = StorageRootsProvider(this)
        albumArtCache = AlbumArtCache()
        playlistRepository = PlaylistRepository(this)
        dapSettingsRepository = DapSettingsRepository(this)
        dapRootOptimizer = DapRootOptimizer(this)
        youTubeAuthStore = YouTubeAuthStore(this)
        YouTubeAuthSession.provider = { youTubeAuthStore.current() }
        onlineThumbnailLoader = OnlineThumbnailLoader(this)
        OnlineStreamResolverRegistry.instance = OnlineStreamResolverImpl()
        onlineBrowseRepository = OnlineBrowseRepository()
        onlineRadioRepository = OnlineRadioRepository()
        OnlineRadioRegistry.provider = object : OnlineRadioProvider {
            override fun fetchRadioTracks(
                seedVideoId: String,
                existingVideoIds: Set<String>
            ): List<AudioTrackItem> =
                onlineRadioRepository.fetchRadioTracks(seedVideoId, existingVideoIds)
                    .map { it.toAudioTrackItem() }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::albumArtCache.isInitialized) return
        if (::onlineThumbnailLoader.isInitialized) onlineThumbnailLoader.clearMemory()
        when {
            level >= TRIM_MEMORY_MODERATE -> {
                albumArtCache.clear()
                if (::onlineBrowseRepository.isInitialized) onlineBrowseRepository.clear()
                if (::onlineRadioRepository.isInitialized) onlineRadioRepository.clear()
            }
            level >= TRIM_MEMORY_UI_HIDDEN -> albumArtCache.trimForBackground()
        }
    }
}
