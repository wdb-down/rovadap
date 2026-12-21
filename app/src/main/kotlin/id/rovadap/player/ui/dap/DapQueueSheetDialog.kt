package id.rovadap.player.ui.dap

import android.content.Context
import android.text.Editable
import android.view.inputmethod.InputMethodManager
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import id.rovadap.core.model.AlbumGroup
import id.rovadap.core.model.ArtistGroup
import id.rovadap.core.model.AudioPlaylist
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.model.GroupedLibrary
import id.rovadap.core.online.NetworkStatus
import id.rovadap.core.online.OnlineBrowseRepository
import id.rovadap.core.online.OnlineNetworkGuard
import id.rovadap.core.online.OnlineSearchRepository
import id.rovadap.core.online.OnlineShelfItem
import id.rovadap.core.online.OnlineTrack
import id.rovadap.core.online.ShelfItemType
import id.rovadap.core.scanner.MetadataLibraryGrouper
import id.rovadap.core.scanner.TrackSearchEngine
import id.rovadap.player.R
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.BottomSheetDapQueueBinding
import id.rovadap.player.ui.browser.BrowserAdapter
import id.rovadap.player.ui.browser.BrowserRow
import id.rovadap.player.ui.online.OnlineBrowseController
import id.rovadap.player.ui.online.YouTubeLoginHelper
import id.rovadap.player.ui.playlist.PlaylistDialogHelper
import id.rovadap.player.ui.track.TrackMenuHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Lightweight Queue / Library / Search overlay inside Dedicated DAP Mode.
 * Library shows a simple category list (Albums, Artists, Playlists, All Tracks)
 * with drill-down to tracks and the full per-track menu, so DAP Mode matches
 * the features of the normal library browser.
 */
class DapQueueSheetDialog(
    context: Context,
    private val app: RovaDapApp,
    private val scope: CoroutineScope
) : BottomSheetDialog(context) {

    private enum class SheetTab { QUEUE, LIBRARY, ONLINE, SEARCH }
    private enum class OnlineFilter { SONGS, ALBUMS, ARTISTS }

    private sealed interface LibraryNode {
        data object Root : LibraryNode
        data object Albums : LibraryNode
        data object Artists : LibraryNode
        data object Playlists : LibraryNode
        data object AllTracks : LibraryNode
        data class AlbumDetail(val album: AlbumGroup) : LibraryNode
        data class ArtistDetail(val artist: ArtistGroup) : LibraryNode
        data class PlaylistDetail(val playlist: AudioPlaylist) : LibraryNode
    }

    private val binding = BottomSheetDapQueueBinding.inflate(LayoutInflater.from(context))
    private var activeTab = SheetTab.QUEUE
    private var searchJob: Job? = null
    private var onlineSearchJob: Job? = null
    private var renderJob: Job? = null

    private val onlineSearchRepo = OnlineSearchRepository()
    private var onlineFilter = OnlineFilter.SONGS
    private var onlineCategory: String = OnlineBrowseRepository.CATEGORY_HOME
    private var onlineResults: List<OnlineTrack> = emptyList()
    private val onlinePool = androidx.recyclerview.widget.RecyclerView.RecycledViewPool()
    private var onlineInitialized = false
    private val onlineController: OnlineBrowseController = OnlineBrowseController(
        browseRepository = app.onlineBrowseRepository,
        scope = scope,
        ensureNetwork = { app.dapRootOptimizer.ensureNetworkAliveForOnline() },
        onLoading = { loading ->
            if (activeTab == SheetTab.ONLINE) {
                binding.progressOnline.visibility = if (loading) View.VISIBLE else View.GONE
            }
        },
        onContent = { rows, title, canGoBack ->
            if (activeTab == SheetTab.ONLINE) {
                showOnlineNav(title, canGoBack)
                adapter.submitList(rows)
            }
        },
        onMessage = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() },
        onCategoryChanged = { cat -> updateOnlineCategoryUi(cat) },
        isLoggedIn = { YouTubeLoginHelper.isLoggedIn(app) }
    )

    private var cachedGroupedLibrary: GroupedLibrary? = null
    private var currentTracks: List<AudioTrackItem> = emptyList()
    private var currentTracksAreQueue = false
    private var currentActivePlaylist: AudioPlaylist? = null

    private var libraryNode: LibraryNode = LibraryNode.Root
    private val libraryBackStack = ArrayDeque<LibraryNode>()

    private val adapter = BrowserAdapter(
        onFolderClick = {},
        onPlaylistClick = { playlist -> openPlaylistDetail(playlist) },
        onPlaylistMoreClick = { playlist, anchor -> showPlaylistMenu(playlist, anchor) },
        onAlbumClick = { album -> navigateLibrary(LibraryNode.AlbumDetail(album)) },
        onAlbumMoreClick = { album, anchor -> showAlbumMenu(album, anchor) },
        onArtistClick = { artist -> navigateLibrary(LibraryNode.ArtistDetail(artist)) },
        onArtistMoreClick = { artist, anchor -> showArtistMenu(artist, anchor) },
        onCategoryClick = { kind -> onCategoryClick(kind) },
        onTrackClick = { row -> handleTrackClick(row) },
        onTrackMoreClick = { row, anchor -> showTrackMenu(row, anchor) },
        onOnlineTrackClick = { track -> playOnlineTrack(track, insertNext = false) },
        onOnlineTrackMoreClick = { track, anchor -> showOnlineTrackMenu(track, anchor) },
        albumArtCache = app.albumArtCache,
        onOnlineShelfItemClick = { item -> handleOnlineShelfItemClick(item) },
        onOnlineShelfItemMore = { item, anchor -> showOnlineTrackMenu(item.toOnlineTrack(), anchor) },
        onOnlinePlayAll = { tracks -> playOnlineQueue(tracks, shuffle = false) },
        onOnlineShuffle = { tracks -> playOnlineQueue(tracks, shuffle = true) },
        sharedOnlinePool = onlinePool,
        onOnlineLoginClick = {
            YouTubeLoginHelper.showLoginOptionsDialog(context, app) { onOnlineAuthChanged() }
        },
        thumbnailLoader = app.onlineThumbnailLoader
    )

    init {
        setContentView(binding.root)
        binding.rvSheetList.layoutManager = LinearLayoutManager(context)
        binding.rvSheetList.adapter = adapter

        binding.btnSheetTabQueue.setOnClickListener { switchTab(SheetTab.QUEUE) }
        binding.btnSheetTabLibrary.setOnClickListener { switchTab(SheetTab.LIBRARY) }
        binding.btnSheetTabOnline.setOnClickListener { switchTab(SheetTab.ONLINE) }
        binding.btnSheetTabSearch.setOnClickListener { switchTab(SheetTab.SEARCH) }

        binding.btnOnlineAccount.setOnClickListener {
            YouTubeLoginHelper.showAccountDialog(context, app) { onOnlineAuthChanged() }
        }
        updateOnlineAccountUi()
        binding.btnOnlineSearchToggle.setOnClickListener { toggleOnlineSearch() }
        binding.btnOnlineSearch.setOnClickListener { runOnlineSearch() }
        binding.btnOnlineSearchClear.setOnClickListener { binding.etOnlineSearch.setText("") }
        binding.etOnlineSearch.setOnEditorActionListener { _, _, _ ->
            runOnlineSearch()
            true
        }
        binding.tabOnlineAll.setOnClickListener { selectOnlineCategory(OnlineBrowseRepository.CATEGORY_HOME) }
        binding.tabOnlineNewReleases.setOnClickListener { selectOnlineCategory(OnlineBrowseRepository.CATEGORY_NEW_RELEASES) }
        binding.tabOnlineCharts.setOnClickListener { selectOnlineCategory(OnlineBrowseRepository.CATEGORY_CHARTS) }
        binding.tabOnlineLibrary.setOnClickListener { selectOnlineCategory(OnlineBrowseRepository.CATEGORY_LIBRARY) }
        binding.chipOnlineSongs.setOnClickListener { selectOnlineFilter(OnlineFilter.SONGS) }
        binding.chipOnlineAlbums.setOnClickListener { selectOnlineFilter(OnlineFilter.ALBUMS) }
        binding.chipOnlineArtists.setOnClickListener { selectOnlineFilter(OnlineFilter.ARTISTS) }
        updateOnlineChipColors()
        updateOnlineCategoryUi(OnlineBrowseRepository.CATEGORY_HOME)

        binding.btnOnlineRadioToggle.setOnClickListener { toggleOnlineRadio() }
        updateOnlineRadioToggle()
        binding.etOnlineSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (s.isNullOrBlank() && activeTab == SheetTab.ONLINE && !onlineController.isHome()) {
                    // Clear -> return to cached Home without refetching.
                    onlineController.showHome(forceRefresh = false)
                }
            }
        })

        binding.btnSheetUp.setOnClickListener { navigateUp() }

        binding.etSheetSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                runSearch(s?.toString().orEmpty())
            }
        })

        switchTab(SheetTab.QUEUE)
    }

    override fun dismiss() {
        searchJob?.cancel()
        onlineSearchJob?.cancel()
        renderJob?.cancel()
        onlineController.cancel()
        super.dismiss()
    }

    private fun switchTab(tab: SheetTab) {
        activeTab = tab
        updateTabColors()
        binding.etSheetSearch.visibility = if (tab == SheetTab.SEARCH) View.VISIBLE else View.GONE
        binding.onlineControlsContainer.visibility = if (tab == SheetTab.ONLINE) View.VISIBLE else View.GONE

        when (tab) {
            SheetTab.QUEUE -> renderQueue()
            SheetTab.LIBRARY -> renderLibraryNode(libraryNode)
            SheetTab.ONLINE -> renderOnlineTab()
            SheetTab.SEARCH -> {
                showNav(false, "")
                runSearch(binding.etSheetSearch.text?.toString().orEmpty())
            }
        }
    }

    private fun updateTabColors() {
        val activeColor = ContextCompat.getColor(context, R.color.accent_gold)
        val inactiveColor = ContextCompat.getColor(context, R.color.text_secondary)
        binding.btnSheetTabQueue.setTextColor(if (activeTab == SheetTab.QUEUE) activeColor else inactiveColor)
        binding.btnSheetTabLibrary.setTextColor(if (activeTab == SheetTab.LIBRARY) activeColor else inactiveColor)
        binding.btnSheetTabOnline.setTextColor(if (activeTab == SheetTab.ONLINE) activeColor else inactiveColor)
        binding.btnSheetTabSearch.setTextColor(if (activeTab == SheetTab.SEARCH) activeColor else inactiveColor)
    }

    private fun showNav(visible: Boolean, title: String) {
        binding.sheetNavRow.visibility = if (visible) View.VISIBLE else View.GONE
        binding.btnSheetUp.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        binding.tvSheetTitle.text = title
    }

    private fun renderQueue() {
        renderJob?.cancel()
        showNav(false, "")
        val queue = app.playerRepository.uiState.value.queue
        currentTracks = queue
        currentTracksAreQueue = true
        currentActivePlaylist = null
        adapter.submitList(queue.mapIndexed { idx, t -> BrowserRow.TrackRow(t, idx) })
    }

    private fun renderLibraryNode(node: LibraryNode) {
        renderJob?.cancel()
        showNav(true, libraryTitle(node))

        if (node !is LibraryNode.Root) {
            binding.btnSheetUp.visibility = View.VISIBLE
        }

        renderJob = scope.launch {
            when (node) {
                LibraryNode.Root -> {
                    val all = loadAllTracksCached()
                    val grouped = loadGrouped()
                    val playlistCount = app.playlistRepository.playlists.value.size
                    if (!isCurrentLibrary(node)) return@launch
                    currentTracks = emptyList()
                    currentTracksAreQueue = false
                    currentActivePlaylist = null
                    adapter.submitList(
                        listOf(
                            BrowserRow.CategoryRow("albums", "Albums", "${grouped.albums.size} album"),
                            BrowserRow.CategoryRow("artists", "Artists", "${grouped.artists.size} artis"),
                            BrowserRow.CategoryRow("playlists", "Playlists", "$playlistCount daftar putar"),
                            BrowserRow.CategoryRow("all_tracks", "All Tracks", "${all.size} track")
                        )
                    )
                }
                LibraryNode.Albums -> {
                    val grouped = loadGrouped()
                    if (!isCurrentLibrary(node)) return@launch
                    binding.tvSheetTitle.text = "Albums (${grouped.albums.size})"
                    currentTracks = emptyList()
                    currentTracksAreQueue = false
                    currentActivePlaylist = null
                    adapter.submitList(grouped.albums.map { BrowserRow.AlbumRow(it) })
                }
                LibraryNode.Artists -> {
                    val grouped = loadGrouped()
                    if (!isCurrentLibrary(node)) return@launch
                    binding.tvSheetTitle.text = "Artists (${grouped.artists.size})"
                    currentTracks = emptyList()
                    currentTracksAreQueue = false
                    currentActivePlaylist = null
                    adapter.submitList(grouped.artists.map { BrowserRow.ArtistRow(it) })
                }
                LibraryNode.Playlists -> {
                    val playlists = app.playlistRepository.playlists.value
                    if (!isCurrentLibrary(node)) return@launch
                    binding.tvSheetTitle.text = "Playlists (${playlists.size})"
                    currentTracks = emptyList()
                    currentTracksAreQueue = false
                    currentActivePlaylist = null
                    val rows = buildList {
                        add(BrowserRow.CategoryRow("new_playlist", "+ Daftar putar baru", "Buat daftar putar baru"))
                        playlists.forEach { add(BrowserRow.PlaylistRow(it)) }
                    }
                    adapter.submitList(rows)
                }
                LibraryNode.AllTracks -> {
                    val tracks = loadAllTracksCached().sortedWith(
                        compareBy<AudioTrackItem>(
                            { it.title.lowercase(Locale.US) },
                            { it.artist.lowercase(Locale.US) },
                            { it.fileName.lowercase(Locale.US) }
                        )
                    )
                    if (!isCurrentLibrary(node)) return@launch
                    binding.tvSheetTitle.text = "All Tracks (${tracks.size})"
                    currentTracks = tracks
                    currentTracksAreQueue = false
                    currentActivePlaylist = null
                    adapter.submitList(tracks.mapIndexed { idx, t -> BrowserRow.TrackRow(t, idx) })
                }
                is LibraryNode.AlbumDetail -> {
                    if (!isCurrentLibrary(node)) return@launch
                    binding.tvSheetTitle.text = node.album.albumName
                    currentTracks = node.album.tracks
                    currentTracksAreQueue = false
                    currentActivePlaylist = null
                    adapter.submitList(node.album.tracks.mapIndexed { idx, t -> BrowserRow.TrackRow(t, idx) })
                }
                is LibraryNode.ArtistDetail -> {
                    if (!isCurrentLibrary(node)) return@launch
                    binding.tvSheetTitle.text = node.artist.artistName
                    currentTracks = node.artist.tracks
                    currentTracksAreQueue = false
                    currentActivePlaylist = null
                    adapter.submitList(node.artist.tracks.mapIndexed { idx, t -> BrowserRow.TrackRow(t, idx) })
                }
                is LibraryNode.PlaylistDetail -> {
                    val pl = app.playlistRepository.playlists.value.firstOrNull { it.id == node.playlist.id }
                        ?: node.playlist
                    if (!isCurrentLibrary(node)) return@launch
                    binding.tvSheetTitle.text = pl.name
                    currentTracks = pl.tracks
                    currentTracksAreQueue = false
                    currentActivePlaylist = pl
                    adapter.submitList(pl.tracks.mapIndexed { idx, t -> BrowserRow.TrackRow(t, idx) })
                }
            }
        }
    }

    private fun libraryTitle(node: LibraryNode): String = when (node) {
        LibraryNode.Root -> "Library"
        LibraryNode.Albums -> "Albums"
        LibraryNode.Artists -> "Artists"
        LibraryNode.Playlists -> "Playlists"
        LibraryNode.AllTracks -> "All Tracks"
        is LibraryNode.AlbumDetail -> node.album.albumName
        is LibraryNode.ArtistDetail -> node.artist.artistName
        is LibraryNode.PlaylistDetail -> node.playlist.name
    }

    private fun isCurrentLibrary(node: LibraryNode): Boolean =
        activeTab == SheetTab.LIBRARY && libraryNode == node

    private fun navigateLibrary(node: LibraryNode) {
        if (activeTab != SheetTab.LIBRARY) {
            activeTab = SheetTab.LIBRARY
            updateTabColors()
            binding.etSheetSearch.visibility = View.GONE
            libraryBackStack.clear()
            libraryNode = LibraryNode.Root
        }
        if (libraryNode != node) {
            libraryBackStack.addLast(libraryNode)
            libraryNode = node
        }
        renderLibraryNode(libraryNode)
    }

    private fun navigateUp() {
        if (activeTab == SheetTab.ONLINE) {
            onlineController.navigateBack()
            return
        }
        if (activeTab != SheetTab.LIBRARY) return
        if (libraryBackStack.isNotEmpty()) {
            libraryNode = libraryBackStack.removeLast()
        } else if (libraryNode != LibraryNode.Root) {
            libraryNode = LibraryNode.Root
        }
        renderLibraryNode(libraryNode)
    }

    private fun onCategoryClick(kind: String) {
        when (kind) {
            "albums" -> navigateLibrary(LibraryNode.Albums)
            "artists" -> navigateLibrary(LibraryNode.Artists)
            "playlists" -> navigateLibrary(LibraryNode.Playlists)
            "all_tracks" -> navigateLibrary(LibraryNode.AllTracks)
            "new_playlist" -> PlaylistDialogHelper.showCreatePlaylistDialog(
                context,
                app.playlistRepository,
                onCreated = {
                    if (activeTab == SheetTab.LIBRARY) renderLibraryNode(libraryNode)
                }
            )
        }
    }

    private fun openPlaylistDetail(playlist: AudioPlaylist) {
        val latest = app.playlistRepository.playlists.value.firstOrNull { it.id == playlist.id } ?: playlist
        navigateLibrary(LibraryNode.PlaylistDetail(latest))
    }

    private fun openArtistByName(artistName: String) {
        scope.launch {
            val key = artistName.trim().lowercase(Locale.US)
            val grouped = loadGrouped()
            val artist = grouped.artists.firstOrNull {
                it.key == key || it.artistName.trim().lowercase(Locale.US) == key
            } ?: loadAllTracksCached()
                .filter { it.artist.trim().equals(artistName.trim(), ignoreCase = true) }
                .takeIf { it.isNotEmpty() }
                ?.let { ArtistGroup(key, artistName, 0, 0, it) }
            if (artist != null) {
                navigateLibrary(LibraryNode.ArtistDetail(artist))
            } else {
                Toast.makeText(context, "Artis tidak ditemukan", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleTrackClick(row: BrowserRow.TrackRow) {
        if (activeTab == SheetTab.QUEUE || currentTracksAreQueue) {
            app.playerRepository.playQueueItemAt(row.trackIndexInFolder)
        } else if (row.trackIndexInFolder in currentTracks.indices) {
            app.playerRepository.playQueue(currentTracks, row.trackIndexInFolder)
        }
        dismiss()
    }

    private fun showTrackMenu(row: BrowserRow.TrackRow, anchor: View) {
        TrackMenuHelper.showTrackMenu(
            anchor = anchor,
            context = context,
            app = app,
            track = row.track,
            scope = scope,
            currentListTracks = currentTracks,
            activePlaylist = currentActivePlaylist.takeIf { activeTab == SheetTab.LIBRARY },
            playlistTrackIndex = row.trackIndexInFolder,
            onPlayNow = { handleTrackClick(row) },
            onMoreByArtist = { openArtistByName(row.track.artist) },
            onDeleted = { onTrackDeleted(row.track) }
        )
    }

    private fun showAlbumMenu(album: AlbumGroup, anchor: View) {
        val menu = PopupMenu(context, anchor)
        menu.menu.add(0, 1, 0, "Putar album")
        menu.menu.add(0, 2, 1, "Tambahkan ke antrean")
        menu.menu.add(0, 3, 2, "Tambahkan ke daftar putar")
        menu.menu.add(0, 4, 3, "Lebih banyak oleh artis")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    app.playerRepository.playQueue(album.tracks, 0)
                    dismiss()
                }
                2 -> {
                    app.playerRepository.addTracksToQueue(album.tracks)
                    Toast.makeText(context, "Ditambahkan ke antrean", Toast.LENGTH_SHORT).show()
                }
                3 -> PlaylistDialogHelper.showAddTracksToPlaylistDialog(
                    context,
                    app.playlistRepository,
                    album.tracks
                )
                4 -> openArtistByName(album.artistName)
            }
            true
        }
        menu.show()
    }

    private fun showArtistMenu(artist: ArtistGroup, anchor: View) {
        val menu = PopupMenu(context, anchor)
        menu.menu.add(0, 1, 0, "Putar semua oleh ${artist.artistName}")
        menu.menu.add(0, 2, 1, "Tambahkan ke antrean")
        menu.menu.add(0, 3, 2, "Tambahkan ke daftar putar")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    app.playerRepository.playQueue(artist.tracks, 0)
                    dismiss()
                }
                2 -> {
                    app.playerRepository.addTracksToQueue(artist.tracks)
                    Toast.makeText(context, "Ditambahkan ke antrean", Toast.LENGTH_SHORT).show()
                }
                3 -> PlaylistDialogHelper.showAddTracksToPlaylistDialog(
                    context,
                    app.playlistRepository,
                    artist.tracks
                )
            }
            true
        }
        menu.show()
    }

    private fun showPlaylistMenu(playlist: AudioPlaylist, anchor: View) {
        val menu = PopupMenu(context, anchor)
        menu.menu.add(0, 1, 0, "Putar daftar putar")
        menu.menu.add(0, 2, 1, "Tambahkan ke antrean")
        menu.menu.add(0, 3, 2, "Ganti nama")
        menu.menu.add(0, 4, 3, "Hapus daftar putar")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    if (playlist.tracks.isNotEmpty()) {
                        app.playerRepository.playQueue(playlist.tracks, 0)
                        dismiss()
                    }
                }
                2 -> {
                    app.playerRepository.addTracksToQueue(playlist.tracks)
                    Toast.makeText(context, "Ditambahkan ke antrean", Toast.LENGTH_SHORT).show()
                }
                3 -> PlaylistDialogHelper.showRenamePlaylistDialog(
                    context,
                    app.playlistRepository,
                    playlist,
                    onRenamed = {
                        if (activeTab == SheetTab.LIBRARY) renderLibraryNode(libraryNode)
                    }
                )
                4 -> confirmDeletePlaylist(playlist)
            }
            true
        }
        menu.show()
    }

    private fun confirmDeletePlaylist(playlist: AudioPlaylist) {
        AlertDialog.Builder(context)
            .setTitle("Hapus daftar putar?")
            .setMessage("\"${playlist.name}\" akan dihapus.")
            .setPositiveButton("Hapus") { _, _ ->
                app.playlistRepository.deletePlaylist(playlist.id)
                if (activeTab == SheetTab.LIBRARY) {
                    if (libraryNode == LibraryNode.Playlists) {
                        renderLibraryNode(LibraryNode.Playlists)
                    }
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun onTrackDeleted(track: AudioTrackItem) {
        app.invalidateLibraryCache()
        cachedGroupedLibrary = null
        app.playlistRepository.playlists.value.forEach { pl ->
            val idx = pl.tracks.indexOfFirst { it.id == track.id }
            if (idx >= 0) {
                app.playlistRepository.removeTrackFromPlaylist(pl.id, idx)
            }
        }
        when (activeTab) {
            SheetTab.QUEUE -> renderQueue()
            SheetTab.SEARCH -> runSearch(binding.etSheetSearch.text?.toString().orEmpty())
            SheetTab.LIBRARY -> reloadLibraryAfterDelete()
            SheetTab.ONLINE -> Unit
        }
    }

    private fun renderOnlineTab() {
        renderJob?.cancel()
        currentTracks = emptyList()
        currentTracksAreQueue = false
        currentActivePlaylist = null
        ensureNetworkAliveForDapOnline()
        checkOnlineNetworkStatus()
        updateOnlineRadioToggle()
        updateOnlineAccountUi()
        if (!onlineInitialized) {
            onlineInitialized = true
            onlineController.showHome(forceRefresh = false)
        } else {
            onlineController.redraw()
        }
    }

    private fun showOnlineNav(title: String, canGoBack: Boolean) {
        binding.sheetNavRow.visibility = View.VISIBLE
        binding.btnSheetUp.visibility = if (canGoBack) View.VISIBLE else View.INVISIBLE
        binding.tvSheetTitle.text = title
    }

    private fun toggleOnlineSearch() {
        val show = binding.onlineSearchRow.visibility != View.VISIBLE
        binding.onlineSearchRow.visibility = if (show) View.VISIBLE else View.GONE
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (show) {
            binding.etOnlineSearch.requestFocus()
            imm?.showSoftInput(binding.etOnlineSearch, InputMethodManager.SHOW_IMPLICIT)
        } else {
            binding.etOnlineSearch.setText("")
            imm?.hideSoftInputFromWindow(binding.etOnlineSearch.windowToken, 0)
            if (!onlineController.isHome()) {
                onlineController.showHome(forceRefresh = false, category = onlineCategory)
            }
        }
    }

    private fun selectOnlineCategory(category: String) {
        onlineCategory = category
        updateOnlineCategoryUi(category)
        onlineController.selectCategory(category)
    }

    // Pustaka requires a login; show the prompt card through OnlineLoginPromptRow.

    private fun updateOnlineCategoryUi(category: String?) {
        if (category != null) onlineCategory = category
        val isHome = category != null
        binding.onlineCategoryTabs.visibility = if (isHome) View.VISIBLE else View.GONE
        if (!isHome) return
        val active = ContextCompat.getColor(context, R.color.accent_online_green)
        val inactive = ContextCompat.getColor(context, R.color.online_text_muted)
        val isAll = onlineCategory == OnlineBrowseRepository.CATEGORY_HOME
        val isNew = onlineCategory == OnlineBrowseRepository.CATEGORY_NEW_RELEASES
        val isCharts = onlineCategory == OnlineBrowseRepository.CATEGORY_CHARTS
        val isLibrary = onlineCategory == OnlineBrowseRepository.CATEGORY_LIBRARY
        binding.tvOnlineTabAll.setTextColor(if (isAll) active else inactive)
        binding.tvOnlineTabNewReleases.setTextColor(if (isNew) active else inactive)
        binding.tvOnlineTabCharts.setTextColor(if (isCharts) active else inactive)
        binding.tvOnlineTabLibrary.setTextColor(if (isLibrary) active else inactive)
        binding.indOnlineAll.visibility = if (isAll) View.VISIBLE else View.INVISIBLE
        binding.indOnlineNewReleases.visibility = if (isNew) View.VISIBLE else View.INVISIBLE
        binding.indOnlineCharts.visibility = if (isCharts) View.VISIBLE else View.INVISIBLE
        binding.indOnlineLibrary.visibility = if (isLibrary) View.VISIBLE else View.INVISIBLE
    }

    private fun updateOnlineAccountUi() {
        val loggedIn = YouTubeLoginHelper.isLoggedIn(app)
        binding.btnOnlineAccount.setColorFilter(
            ContextCompat.getColor(
                context,
                if (loggedIn) R.color.accent_online_green else R.color.online_text_light
            )
        )
    }

    private fun onOnlineAuthChanged() {
        updateOnlineAccountUi()
        if (activeTab == SheetTab.ONLINE && onlineCategory == OnlineBrowseRepository.CATEGORY_LIBRARY) {
            onlineController.showHome(forceRefresh = true, category = onlineCategory)
        }
    }

    private fun toggleOnlineRadio() {
        val next = !app.playerRepository.isRadioAutoQueueEnabled()
        app.playerRepository.setRadioAutoQueueEnabled(next)
        updateOnlineRadioToggle()
        Toast.makeText(context, if (next) "Radio Auto-Queue: ON" else "Radio Auto-Queue: OFF", Toast.LENGTH_SHORT).show()
    }

    private fun updateOnlineRadioToggle() {
        val on = app.playerRepository.isRadioAutoQueueEnabled()
        binding.btnOnlineRadioToggle.text = if (on) "Radio: ON" else "Radio: OFF"
        binding.btnOnlineRadioToggle.setTextColor(
            ContextCompat.getColor(context, if (on) R.color.accent_online_green else R.color.online_text_muted)
        )
    }

    private fun handleOnlineShelfItemClick(item: OnlineShelfItem) {
        when (item.type) {
            ShelfItemType.SONG -> playOnlineTrack(item.toOnlineTrack(), insertNext = false)
            ShelfItemType.ALBUM -> onlineController.openAlbum(item.browseId)
            ShelfItemType.ARTIST -> onlineController.openArtist(item.browseId)
            ShelfItemType.PLAYLIST -> {
                val browseId = item.browseId.ifBlank {
                    item.playlistId.takeIf { it.isNotBlank() }?.let { "VL$it" }.orEmpty()
                }
                onlineController.openAlbum(browseId)
            }
        }
    }

    private fun playOnlineQueue(tracks: List<OnlineTrack>, shuffle: Boolean) {
        if (tracks.isEmpty()) return
        ensureNetworkAliveForDapOnline()
        val items = tracks.map { it.toAudioTrackItem() }
        val ordered = if (shuffle) items.shuffled() else items
        app.playerRepository.playQueue(ordered, 0)
        Toast.makeText(
            context,
            if (shuffle) "Acak: ${ordered.first().title}" else "Memutar: ${ordered.first().title}",
            Toast.LENGTH_SHORT
        ).show()
        dismiss()
    }

    private fun ensureNetworkAliveForDapOnline() {
        scope.launch(Dispatchers.IO) {
            app.dapRootOptimizer.ensureNetworkAliveForOnline()
        }
    }

    private fun checkOnlineNetworkStatus() {
        scope.launch {
            val status = withContext(Dispatchers.IO) {
                app.dapRootOptimizer.ensureNetworkAliveForOnline()
                OnlineNetworkGuard.check(context)
            }
            if (activeTab != SheetTab.ONLINE) return@launch
            when (status) {
                NetworkStatus.OK -> {
                    binding.tvOnlineNetworkBanner.visibility = View.GONE
                }
                NetworkStatus.NO_INTERNET -> {
                    binding.tvOnlineNetworkBanner.visibility = View.VISIBLE
                    binding.tvOnlineNetworkBanner.text = "No internet connection"
                }
                NetworkStatus.BLOCKED -> {
                    binding.tvOnlineNetworkBanner.visibility = View.VISIBLE
                    binding.tvOnlineNetworkBanner.text = "Network blocked (restricted_networking_mode=1). Check app network permission."
                }
                NetworkStatus.UNKNOWN -> {
                    binding.tvOnlineNetworkBanner.visibility = View.VISIBLE
                    binding.tvOnlineNetworkBanner.text = "Network status unknown"
                }
            }
        }
    }

    private fun selectOnlineFilter(filter: OnlineFilter) {
        onlineFilter = filter
        updateOnlineChipColors()
        if (binding.etOnlineSearch.text?.toString()?.isNotBlank() == true) {
            runOnlineSearch()
        }
    }

    private fun updateOnlineChipColors() {
        val activeColor = ContextCompat.getColor(context, R.color.accent_online_green)
        val inactiveColor = ContextCompat.getColor(context, R.color.online_text_muted)
        binding.chipOnlineSongs.setTextColor(if (onlineFilter == OnlineFilter.SONGS) activeColor else inactiveColor)
        binding.chipOnlineAlbums.setTextColor(if (onlineFilter == OnlineFilter.ALBUMS) activeColor else inactiveColor)
        binding.chipOnlineArtists.setTextColor(if (onlineFilter == OnlineFilter.ARTISTS) activeColor else inactiveColor)
    }

    private fun runOnlineSearch() {
        val query = binding.etOnlineSearch.text?.toString()?.trim().orEmpty()
        if (query.isBlank()) return
        onlineSearchJob?.cancel()
        binding.progressOnline.visibility = View.VISIBLE
        onlineSearchJob = scope.launch {
            val filter = onlineFilter
            if (filter == OnlineFilter.SONGS) {
                val results = withContext(Dispatchers.IO) {
                    app.dapRootOptimizer.ensureNetworkAliveForOnline()
                    onlineSearchRepo.searchSongs(query)
                }
                binding.progressOnline.visibility = View.GONE
                onlineResults = results
                if (activeTab == SheetTab.ONLINE) {
                    onlineController.showSearchResults(query, results)
                    if (results.isEmpty()) {
                        Toast.makeText(context, "Tidak ada hasil", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                val items = withContext(Dispatchers.IO) {
                    app.dapRootOptimizer.ensureNetworkAliveForOnline()
                    if (filter == OnlineFilter.ALBUMS) onlineSearchRepo.searchAlbums(query)
                    else onlineSearchRepo.searchArtists(query)
                }
                binding.progressOnline.visibility = View.GONE
                if (activeTab == SheetTab.ONLINE) {
                    onlineController.showSearchShelfItems(
                        query,
                        if (filter == OnlineFilter.ALBUMS) OnlineBrowseController.KIND_ALBUMS
                        else OnlineBrowseController.KIND_ARTISTS,
                        items
                    )
                    if (items.isEmpty()) {
                        Toast.makeText(context, "Tidak ada hasil", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun playOnlineTrack(track: OnlineTrack, insertNext: Boolean) {
        ensureNetworkAliveForDapOnline()
        val item = track.toAudioTrackItem()
        if (insertNext) {
            app.playerRepository.playNext(item)
            Toast.makeText(context, "Diputar selanjutnya: ${track.title}", Toast.LENGTH_SHORT).show()
        } else {
            app.playerRepository.playQueue(listOf(item), 0)
            Toast.makeText(context, "Memutar: ${track.title}", Toast.LENGTH_SHORT).show()
            dismiss()
        }
    }

    private fun addOnlineToQueue(track: OnlineTrack) {
        ensureNetworkAliveForDapOnline()
        app.playerRepository.addToQueue(track.toAudioTrackItem())
        Toast.makeText(context, "Ditambahkan ke antrean: ${track.title}", Toast.LENGTH_SHORT).show()
    }

    private fun showOnlineTrackMenu(track: OnlineTrack, anchor: View) {
        val menu = PopupMenu(context, anchor)
        menu.menu.add(0, 1, 0, "Putar")
        menu.menu.add(0, 2, 1, "Putar selanjutnya")
        menu.menu.add(0, 3, 2, "Tambahkan ke antrean")
        menu.menu.add(0, 4, 3, "Mulai Radio")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> playOnlineTrack(track, insertNext = false)
                2 -> playOnlineTrack(track, insertNext = true)
                3 -> addOnlineToQueue(track)
                4 -> startOnlineRadio(track)
            }
            true
        }
        menu.show()
    }

    private fun startOnlineRadio(track: OnlineTrack) {
        ensureNetworkAliveForDapOnline()
        app.playerRepository.startRadio(track.toAudioTrackItem())
        Toast.makeText(context, "Radio: ${track.title}", Toast.LENGTH_SHORT).show()
        dismiss()
    }

    private fun reloadLibraryAfterDelete() {
        val node = libraryNode
        when (node) {
            is LibraryNode.AlbumDetail, is LibraryNode.ArtistDetail -> {
                scope.launch {
                    val grouped = loadGrouped()
                    if (activeTab != SheetTab.LIBRARY || libraryNode != node) return@launch
                    val updated: LibraryNode? = when (node) {
                        is LibraryNode.AlbumDetail -> (grouped.albums + grouped.singles)
                            .firstOrNull { it.key == node.album.key && it.tracks.isNotEmpty() }
                            ?.let { LibraryNode.AlbumDetail(it) }
                        is LibraryNode.ArtistDetail -> grouped.artists
                            .firstOrNull { it.key == node.artist.key && it.tracks.isNotEmpty() }
                            ?.let { LibraryNode.ArtistDetail(it) }
                        else -> null
                    }
                    if (updated != null) {
                        libraryNode = updated
                    } else {
                        libraryBackStack.clear()
                        libraryNode = LibraryNode.Root
                    }
                    renderLibraryNode(libraryNode)
                }
            }
            is LibraryNode.PlaylistDetail -> {
                val pl = app.playlistRepository.playlists.value.firstOrNull { it.id == node.playlist.id }
                if (pl != null && pl.tracks.isNotEmpty()) {
                    libraryNode = LibraryNode.PlaylistDetail(pl)
                } else {
                    libraryBackStack.clear()
                    libraryNode = LibraryNode.Playlists
                }
                renderLibraryNode(libraryNode)
            }
            else -> renderLibraryNode(node)
        }
    }

    private fun runSearch(query: String) {
        searchJob?.cancel()
        searchJob = scope.launch {
            if (query.isNotEmpty()) delay(200L)
            val all = loadAllTracksCached()
            val matched = if (query.isBlank()) {
                all
            } else {
                withContext(Dispatchers.IO) { TrackSearchEngine.filterTracks(all, query) }
            }
            if (activeTab == SheetTab.SEARCH) {
                currentTracks = matched
                currentTracksAreQueue = false
                currentActivePlaylist = null
                adapter.submitList(matched.mapIndexed { idx, t -> BrowserRow.TrackRow(t, idx) })
            }
        }
    }

    private suspend fun loadAllTracksCached(): List<AudioTrackItem> =
        app.loadAllLibraryTracks()

    private suspend fun loadGrouped(): GroupedLibrary {
        cachedGroupedLibrary?.let { return it }
        val grouped = MetadataLibraryGrouper.groupAll(loadAllTracksCached())
        cachedGroupedLibrary = grouped
        return grouped
    }
}
