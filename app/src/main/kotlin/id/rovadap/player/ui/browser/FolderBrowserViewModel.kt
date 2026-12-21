package id.rovadap.player.ui.browser

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.rovadap.core.model.AlbumGroup
import id.rovadap.core.model.ArtistGroup
import id.rovadap.core.model.AudioPlaylist
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.model.FolderContents
import id.rovadap.core.model.GroupedLibrary
import id.rovadap.core.model.StorageRoot
import id.rovadap.core.scanner.LibraryTracksLoader
import id.rovadap.core.scanner.MetadataLibraryGrouper
import id.rovadap.core.scanner.TrackSearchEngine
import id.rovadap.player.RovaDapApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FolderBrowserUiState(
    val roots: List<StorageRoot> = emptyList(),
    val selectedRootPath: String = FolderBrowserViewModel.AUTO_MUSIC_ROOT,
    val contents: FolderContents? = null,
    val playlists: List<AudioPlaylist> = emptyList(),
    val activePlaylist: AudioPlaylist? = null,
    val groupedLibrary: GroupedLibrary = GroupedLibrary(),
    val activeAlbum: AlbumGroup? = null,
    val activeArtist: ArtistGroup? = null,
    val activeArtistReleases: List<AlbumGroup> = emptyList(),
    val searchQuery: String = "",
    val searchResults: List<AudioTrackItem>? = null,
    val isLoading: Boolean = false
)

class FolderBrowserViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as RovaDapApp
    private val _uiState = MutableStateFlow(FolderBrowserUiState())
    val uiState: StateFlow<FolderBrowserUiState> = _uiState.asStateFlow()

    private var browseJob: Job? = null
    private var searchJob: Job? = null
    private var cachedGlobalTracks: List<AudioTrackItem>? = null

    init {
        viewModelScope.launch {
            app.playlistRepository.playlists.collect { list ->
                val activeId = _uiState.value.activePlaylist?.id
                val updatedActive = activeId?.let { id -> list.firstOrNull { it.id == id } }
                _uiState.update { state ->
                    state.copy(
                        playlists = list,
                        activePlaylist = updatedActive
                    )
                }
                if (_uiState.value.searchQuery.isNotBlank() && updatedActive != null) {
                    setSearchQuery(_uiState.value.searchQuery)
                }
            }
        }
    }

    fun refreshRootsAndOpenDefault() {
        val physicalRoots = app.storageRootsProvider.getStorageRoots()
        val allRoots = listOf(
            StorageRoot(path = AUTO_MUSIC_ROOT, label = "Music Folders", isRemovable = false),
            StorageRoot(path = ALL_TRACKS_ROOT, label = "Tracks", isRemovable = false),
            StorageRoot(path = ALBUMS_ROOT, label = "Albums", isRemovable = false),
            StorageRoot(path = SINGLES_ROOT, label = "Singles", isRemovable = false),
            StorageRoot(path = ARTISTS_ROOT, label = "Artists", isRemovable = false),
            StorageRoot(path = PLAYLISTS_ROOT, label = "Playlists", isRemovable = false)
        ) + physicalRoots

        val currentPath = _uiState.value.contents?.currentPath
        val selectedRoot = _uiState.value.selectedRootPath

        _uiState.update { it.copy(roots = allRoots) }

        when (selectedRoot) {
            PLAYLISTS_ROOT -> showPlaylistsRoot()
            ALL_TRACKS_ROOT -> loadAllTracksView()
            ALBUMS_ROOT, SINGLES_ROOT, ARTISTS_ROOT -> loadGroupedLibrary(selectedRoot)
            AUTO_MUSIC_ROOT -> {
                if (currentPath == null || currentPath == AUTO_MUSIC_ROOT ||
                    currentPath == "Auto-Detected Music Folders"
                ) {
                    loadAutoMusicFolders(physicalRoots)
                } else {
                    openFolder(currentPath)
                }
            }
            else -> {
                if (currentPath != null) openFolder(currentPath) else openFolder(selectedRoot)
            }
        }
    }

    fun selectRoot(root: StorageRoot) {
        _uiState.update {
            it.copy(
                selectedRootPath = root.path,
                activePlaylist = null,
                activeAlbum = null,
                activeArtist = null,
                activeArtistReleases = emptyList(),
                searchQuery = "",
                searchResults = null
            )
        }
        when (root.path) {
            AUTO_MUSIC_ROOT -> loadAutoMusicFolders(physicalRootsOnly())
            ALL_TRACKS_ROOT -> loadAllTracksView()
            ALBUMS_ROOT, SINGLES_ROOT, ARTISTS_ROOT -> loadGroupedLibrary(root.path)
            PLAYLISTS_ROOT -> showPlaylistsRoot()
            else -> openFolder(root.path)
        }
    }

    private fun loadAllTracksView() {
        browseJob?.cancel()
        browseJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, activeAlbum = null, activeArtist = null) }
            val allTracks = withContext(Dispatchers.IO) {
                loadAllTracksCached().sortedWith(
                    compareBy<AudioTrackItem>(
                        { it.title.lowercase(java.util.Locale.US) },
                        { it.artist.lowercase(java.util.Locale.US) },
                        { it.fileName.lowercase(java.util.Locale.US) }
                    )
                )
            }
            _uiState.update {
                it.copy(
                    contents = FolderContents(
                        currentPath = "All Tracks (${allTracks.size})",
                        parentPath = null,
                        subFolders = emptyList(),
                        tracks = allTracks
                    ),
                    isLoading = false
                )
            }
        }
    }

    private fun loadGroupedLibrary(rootPath: String) {
        browseJob?.cancel()
        browseJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, activeAlbum = null, activeArtist = null) }
            val grouped = withContext(Dispatchers.IO) {
                val tracks = loadAllTracksCached()
                MetadataLibraryGrouper.groupAll(tracks)
            }
            val header = when (rootPath) {
                ALBUMS_ROOT -> "Albums (${grouped.albums.size})"
                SINGLES_ROOT -> "Singles (${grouped.singles.size})"
                ARTISTS_ROOT -> "Artists (${grouped.artists.size})"
                else -> "Library"
            }
            _uiState.update {
                it.copy(
                    groupedLibrary = grouped,
                    contents = FolderContents(
                        currentPath = header,
                        parentPath = null,
                        subFolders = emptyList(),
                        tracks = emptyList()
                    ),
                    isLoading = false
                )
            }
        }
    }

    fun openAlbum(album: AlbumGroup) {
        _uiState.update {
            it.copy(
                activeAlbum = album,
                contents = FolderContents(
                    currentPath = if (album.isSingle) {
                        "Single: ${album.albumName}"
                    } else {
                        "Album: ${album.albumName}"
                    },
                    parentPath = if (it.activeArtist != null) ARTISTS_ROOT else it.selectedRootPath,
                    subFolders = emptyList(),
                    tracks = album.tracks
                ),
                isLoading = false
            )
        }
    }

    fun openArtist(artist: ArtistGroup) {
        val releases = MetadataLibraryGrouper.groupArtistReleases(artist)
        _uiState.update {
            it.copy(
                activeArtist = artist,
                activeAlbum = null,
                activeArtistReleases = releases,
                contents = FolderContents(
                    currentPath = "Artist: ${artist.artistName}",
                    parentPath = ARTISTS_ROOT,
                    subFolders = emptyList(),
                    tracks = artist.tracks
                ),
                isLoading = false
            )
        }
    }

    private fun showPlaylistsRoot() {
        _uiState.update {
            it.copy(
                activePlaylist = null,
                activeAlbum = null,
                activeArtist = null,
                contents = FolderContents(
                    currentPath = "Saved Playlists",
                    parentPath = null,
                    subFolders = emptyList(),
                    tracks = emptyList()
                ),
                isLoading = false
            )
        }
    }

    fun openPlaylist(playlist: AudioPlaylist) {
        _uiState.update {
            it.copy(
                selectedRootPath = PLAYLISTS_ROOT,
                activePlaylist = playlist,
                activeAlbum = null,
                activeArtist = null,
                contents = FolderContents(
                    currentPath = "Playlist: ${playlist.name}",
                    parentPath = PLAYLISTS_ROOT,
                    subFolders = emptyList(),
                    tracks = playlist.tracks
                ),
                isLoading = false
            )
        }
    }

    fun playPlaylist(playlist: AudioPlaylist) {
        if (playlist.tracks.isEmpty()) return
        app.playerRepository.playQueue(playlist.tracks, 0)
    }

    fun playTracks(tracks: List<AudioTrackItem>, startIndex: Int = 0) {
        if (startIndex in tracks.indices) {
            app.playerRepository.playQueue(tracks, startIndex)
        }
    }

    fun currentDisplayedTracks(): List<AudioTrackItem> {
        val state = _uiState.value
        return state.searchResults
            ?: state.activePlaylist?.tracks
            ?: state.activeAlbum?.tracks
            ?: state.activeArtist?.tracks
            ?: state.contents?.tracks
            ?: emptyList()
    }

    /**
     * Plays all tracks from the same album as [track], starting at [track].
     */
    fun playAlbumFrom(track: AudioTrackItem) {
        viewModelScope.launch {
            val all = withContext(Dispatchers.IO) {
                cachedGlobalTracks?.takeIf { it.isNotEmpty() } ?: loadAllTracksCached()
            }
            val albumName = track.album.trim()
            val artistName = track.artist.trim()
            val isGeneric = albumName.isBlank() ||
                albumName.equals("Unknown Album", ignoreCase = true) ||
                albumName.equals("Single", ignoreCase = true)
            val albumTracks = all.filter { t ->
                t.album.trim().equals(albumName, ignoreCase = true) &&
                    (!isGeneric || t.artist.trim().equals(artistName, ignoreCase = true))
            }.sortedWith(
                compareBy<AudioTrackItem>(
                    { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                    { it.title.lowercase(java.util.Locale.US) }
                )
            )
            val queue = albumTracks.ifEmpty { listOf(track) }
            val startIndex = queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
            app.playerRepository.playQueue(queue, startIndex)
        }
    }

    /**
     * Opens the Artists page focused on [artistName] ("Lebih banyak oleh artis").
     */
    fun openMoreByArtist(artistName: String) {
        browseJob?.cancel()
        browseJob = viewModelScope.launch {
            val key = artistName.trim().lowercase(java.util.Locale.US)
            val (grouped, matches) = withContext(Dispatchers.IO) {
                val existing = _uiState.value.groupedLibrary
                val lib = if (existing.artists.isNotEmpty()) {
                    existing
                } else {
                    MetadataLibraryGrouper.groupAll(loadAllTracksCached())
                }
                val target = lib.artists.firstOrNull {
                    it.artistName.trim().lowercase(java.util.Locale.US) == key
                } ?: lib.artists.firstOrNull { artist ->
                    artist.tracks.any { it.artist.trim().equals(artistName.trim(), ignoreCase = true) }
                }
                lib to target
            }
            _uiState.update {
                it.copy(
                    groupedLibrary = grouped,
                    selectedRootPath = ARTISTS_ROOT,
                    activePlaylist = null,
                    activeAlbum = null,
                    searchQuery = "",
                    searchResults = null
                )
            }
            if (matches != null) {
                openArtist(matches)
            } else {
                val fallback = withContext(Dispatchers.IO) {
                    loadAllTracksCached().filter {
                        it.artist.trim().equals(artistName.trim(), ignoreCase = true)
                    }
                }
                if (fallback.isNotEmpty()) {
                    openArtist(
                        ArtistGroup(
                            key = key,
                            artistName = artistName,
                            albumCount = 0,
                            singleCount = 0,
                            tracks = fallback
                        )
                    )
                } else {
                    loadGroupedLibrary(ARTISTS_ROOT)
                }
            }
        }
    }

    /**
     * Refreshes views after deleting an audio file from storage.
     */
    fun onTrackDeleted(track: AudioTrackItem) {
        cachedGlobalTracks = null
        app.invalidateLibraryCache()
        viewModelScope.launch {
            app.playlistRepository.playlists.value.forEach { pl ->
                val idx = pl.tracks.indexOfFirst { it.id == track.id }
                if (idx >= 0) {
                    app.playlistRepository.removeTrackFromPlaylist(pl.id, idx)
                }
            }
        }
        refreshRootsAndOpenDefault()
    }

    private fun loadAutoMusicFolders(physicalRoots: List<StorageRoot>) {
        browseJob?.cancel()
        browseJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    activePlaylist = null,
                    activeAlbum = null,
                    activeArtist = null
                )
            }
            val folders = app.folderScanner.discoverAllMusicFolders(physicalRoots)
            _uiState.update {
                it.copy(
                    contents = FolderContents(
                        currentPath = "Auto-Detected Music Folders",
                        parentPath = null,
                        subFolders = folders,
                        tracks = emptyList()
                    ),
                    isLoading = false
                )
            }
        }
    }

    fun openFolder(path: String) {
        when (path) {
            AUTO_MUSIC_ROOT -> {
                loadAutoMusicFolders(physicalRootsOnly())
                return
            }
            ALL_TRACKS_ROOT -> {
                loadAllTracksView()
                return
            }
            PLAYLISTS_ROOT -> {
                showPlaylistsRoot()
                return
            }
            ALBUMS_ROOT, SINGLES_ROOT, ARTISTS_ROOT -> {
                loadGroupedLibrary(path)
                return
            }
        }
        browseJob?.cancel()
        browseJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    activePlaylist = null,
                    activeAlbum = null,
                    activeArtist = null
                )
            }
            val physicalRootSet = physicalRootsOnly().map { it.path }.toSet()
            val result = app.folderScanner.browseFolder(path, physicalRootSet)
            val effectiveParent = if (_uiState.value.selectedRootPath == AUTO_MUSIC_ROOT) {
                AUTO_MUSIC_ROOT
            } else {
                result.parentPath
            }
            _uiState.update {
                it.copy(
                    contents = result.copy(parentPath = effectiveParent),
                    isLoading = false
                )
            }
        }
    }

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        if (query.isBlank()) {
            _uiState.update { it.copy(searchResults = null) }
            return
        }

        searchJob = viewModelScope.launch {
            delay(200L)
            val activePl = _uiState.value.activePlaylist
            val activeAlbum = _uiState.value.activeAlbum
            val activeArtist = _uiState.value.activeArtist
            val currentTracks = _uiState.value.contents?.tracks.orEmpty()
            val results = withContext(Dispatchers.IO) {
                when {
                    activePl != null -> TrackSearchEngine.filterTracks(activePl.tracks, query)
                    activeAlbum != null -> TrackSearchEngine.filterTracks(activeAlbum.tracks, query)
                    activeArtist != null -> TrackSearchEngine.filterTracks(activeArtist.tracks, query)
                    else -> {
                        val localMatches = TrackSearchEngine.filterTracks(currentTracks, query)
                        val global = loadAllTracksCached()
                        val globalMatches = TrackSearchEngine.filterTracks(global, query)
                        if (localMatches.isEmpty()) {
                            globalMatches
                        } else {
                            val seen = localMatches.map { it.id }.toHashSet()
                            localMatches + globalMatches.filter { seen.add(it.id) }
                        }
                    }
                }
            }
            _uiState.update { it.copy(searchResults = results) }
        }
    }

    suspend fun loadFolderTracksForPlaylist(folderPath: String): List<AudioTrackItem> {
        val physicalRootSet = physicalRootsOnly().map { it.path }.toSet()
        return app.folderScanner.browseFolder(folderPath, physicalRootSet).tracks
    }

    fun navigateUp(): Boolean {
        val state = _uiState.value
        if (state.searchQuery.isNotBlank()) {
            setSearchQuery("")
            return true
        }
        if (state.activeAlbum != null && state.activeArtist != null) {
            openArtist(state.activeArtist)
            return true
        }
        if (state.activeAlbum != null) {
            _uiState.update { it.copy(activeAlbum = null) }
            loadGroupedLibrary(state.selectedRootPath)
            return true
        }
        if (state.activeArtist != null) {
            _uiState.update { it.copy(activeArtist = null, activeArtistReleases = emptyList()) }
            loadGroupedLibrary(ARTISTS_ROOT)
            return true
        }
        val parent = state.contents?.parentPath ?: return false
        openFolder(parent)
        return true
    }

    fun playTrackAt(index: Int) {
        val state = _uiState.value
        val tracks = when {
            state.searchResults != null -> state.searchResults
            state.activeAlbum != null -> state.activeAlbum.tracks
            state.activeArtist != null -> state.activeArtist.tracks
            state.activePlaylist != null -> state.activePlaylist.tracks
            else -> state.contents?.tracks.orEmpty()
        }
        if (index in tracks.indices) {
            app.playerRepository.playQueue(tracks, index)
        }
    }

    private suspend fun loadAllTracksCached(): List<AudioTrackItem> {
        cachedGlobalTracks?.let { if (it.isNotEmpty()) return it }
        val loaded = app.loadAllLibraryTracks()
        cachedGlobalTracks = loaded
        return loaded
    }

    private fun physicalRootsOnly(): List<StorageRoot> {
        return _uiState.value.roots.filter {
            it.path != AUTO_MUSIC_ROOT &&
                it.path != ALL_TRACKS_ROOT &&
                it.path != ALBUMS_ROOT &&
                it.path != SINGLES_ROOT &&
                it.path != ARTISTS_ROOT &&
                it.path != PLAYLISTS_ROOT
        }
    }

    companion object {
        const val AUTO_MUSIC_ROOT = "__auto_music_folders__"
        const val ALL_TRACKS_ROOT = "__all_tracks__"
        const val ALBUMS_ROOT = "__albums__"
        const val SINGLES_ROOT = "__singles__"
        const val ARTISTS_ROOT = "__artists__"
        const val PLAYLISTS_ROOT = "__playlists__"
    }
}
