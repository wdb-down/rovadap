package id.rovadap.player.ui.online

import id.rovadap.core.online.OnlineArtistDetail
import id.rovadap.core.online.OnlineBrowseError
import id.rovadap.core.online.OnlineAlbumDetail
import id.rovadap.core.online.OnlineBrowseRepository
import id.rovadap.core.online.OnlineHomeResult
import id.rovadap.core.online.OnlineHomeShelf
import id.rovadap.core.online.OnlineShelfItem
import id.rovadap.core.online.OnlineTrack
import id.rovadap.player.ui.browser.BrowserRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared in-place navigation controller for the Online tab (MainActivity fragment
 * and DAP Mode bottom sheet). Handles Home shelves per category tab, Search results,
 * Album detail and Artist detail with a lightweight back stack and cached responses.
 */
class OnlineBrowseController(
    private val browseRepository: OnlineBrowseRepository,
    private val scope: CoroutineScope,
    private val ensureNetwork: () -> Unit = {},
    private val onLoading: (Boolean) -> Unit,
    private val onContent: (rows: List<BrowserRow>, title: String, canGoBack: Boolean) -> Unit,
    private val onMessage: (String) -> Unit = {},
    private val onCategoryChanged: (category: String?) -> Unit = {},
    private val isLoggedIn: () -> Boolean = { true }
) {

    private sealed interface Screen {
        data class Home(val category: String = OnlineBrowseRepository.CATEGORY_HOME) : Screen
        data class Search(val query: String, val kind: String = KIND_SONGS) : Screen
        data class Album(val browseId: String) : Screen
        data class Artist(val browseId: String) : Screen
    }

    private var screen: Screen = Screen.Home()
    private val backStack = ArrayDeque<Screen>()
    private var loadJob: Job? = null
    private var lastSearchQuery: String = ""
    private var lastSearchResults: List<OnlineTrack> = emptyList()
    private var lastSearchItems: List<OnlineShelfItem> = emptyList()

    fun isHome(): Boolean = screen is Screen.Home

    fun isSearch(): Boolean = screen is Screen.Search

    fun currentCategory(): String = (screen as? Screen.Home)?.category
        ?: OnlineBrowseRepository.CATEGORY_HOME

    fun currentTitle(): String = when (val s = screen) {
        is Screen.Home -> HOME_TITLE
        is Screen.Search -> "Hasil: ${s.query}"
        is Screen.Album -> browseRepository.cachedAlbum(s.browseId)?.title ?: "Album"
        is Screen.Artist -> browseRepository.cachedArtist(s.browseId)?.name ?: "Artis"
    }

    fun showHome(
        forceRefresh: Boolean = false,
        category: String = currentCategory()
    ) {
        loadJob?.cancel()
        screen = Screen.Home(category)
        backStack.clear()
        lastSearchResults = emptyList()
        lastSearchItems = emptyList()
        lastSearchQuery = ""
        if (category == OnlineBrowseRepository.CATEGORY_LIBRARY && !isLoggedIn()) {
            onLoading(false)
            emitHome(OnlineHomeResult(emptyList()), category)
            return
        }
        if (!forceRefresh) {
            val cached = browseRepository.cachedHome(category)
            if (cached != null) {
                emitHome(cached, category)
                return
            }
        }
        loadHome(forceRefresh, category)
    }

    /** Switches the Home category tab (Semuanya / Keluaran terbaru / Bagan). */
    fun selectCategory(category: String) {
        showHome(forceRefresh = false, category = category)
    }

    fun showSearchResults(query: String, tracks: List<OnlineTrack>) {
        loadJob?.cancel()
        screen = Screen.Search(query, KIND_SONGS)
        backStack.clear()
        lastSearchQuery = query
        lastSearchResults = tracks
        lastSearchItems = emptyList()
        onLoading(false)
        emitNonHome(tracks.map { BrowserRow.OnlineRow(it) }, "Hasil: $query")
    }

    fun showSearchShelfItems(query: String, kind: String, items: List<OnlineShelfItem>) {
        loadJob?.cancel()
        screen = Screen.Search(query, kind)
        backStack.clear()
        lastSearchQuery = query
        lastSearchResults = emptyList()
        lastSearchItems = items
        onLoading(false)
        emitNonHome(items.map { BrowserRow.OnlineShelfItemRow(it) }, "Hasil: $query")
    }

    fun openAlbum(browseId: String, forceRefresh: Boolean = false) {
        if (browseId.isBlank()) return
        val target = Screen.Album(browseId)
        if (screen != target) {
            backStack.addLast(screen)
            screen = target
        }
        val cached = if (forceRefresh) null else browseRepository.cachedAlbum(browseId)
        if (cached != null) {
            emitAlbum(cached)
        } else {
            loadAlbum(browseId, forceRefresh)
        }
    }

    fun openArtist(browseId: String, forceRefresh: Boolean = false) {
        if (browseId.isBlank()) return
        val target = Screen.Artist(browseId)
        if (screen != target) {
            backStack.addLast(screen)
            screen = target
        }
        val cached = if (forceRefresh) null else browseRepository.cachedArtist(browseId)
        if (cached != null) {
            emitArtist(cached)
        } else {
            loadArtist(browseId, forceRefresh)
        }
    }

    /** Returns true when navigation moved back one level. */
    fun navigateBack(): Boolean {
        if (backStack.isEmpty()) return false
        val target = backStack.removeLast()
        screen = target
        when (target) {
            is Screen.Home -> {
                val cached = browseRepository.cachedHome(target.category)
                if (cached != null) emitHome(cached, target.category) else loadHome(false, target.category)
            }
            is Screen.Search -> {
                onLoading(false)
                val rows = if (target.kind == KIND_SONGS) {
                    lastSearchResults.map { BrowserRow.OnlineRow(it) }
                } else {
                    lastSearchItems.map { BrowserRow.OnlineShelfItemRow(it) }
                }
                emitNonHome(rows, "Hasil: ${target.query}")
            }
            is Screen.Album -> {
                val cached = browseRepository.cachedAlbum(target.browseId)
                if (cached != null) emitAlbum(cached) else loadAlbum(target.browseId, false)
            }
            is Screen.Artist -> {
                val cached = browseRepository.cachedArtist(target.browseId)
                if (cached != null) emitArtist(cached) else loadArtist(target.browseId, false)
            }
        }
        return true
    }

    /** Re-emits current screen from cache (or reloads when not cached). */
    fun redraw() {
        when (val s = screen) {
            is Screen.Home -> {
                val cached = browseRepository.cachedHome(s.category)
                if (cached != null) emitHome(cached, s.category) else loadHome(false, s.category)
            }
            is Screen.Search -> {
                val rows = if (s.kind == KIND_SONGS) {
                    lastSearchResults.map { BrowserRow.OnlineRow(it) }
                } else {
                    lastSearchItems.map { BrowserRow.OnlineShelfItemRow(it) }
                }
                emitNonHome(rows, "Hasil: ${s.query}")
            }
            is Screen.Album -> {
                val cached = browseRepository.cachedAlbum(s.browseId)
                if (cached != null) emitAlbum(cached) else loadAlbum(s.browseId, false)
            }
            is Screen.Artist -> {
                val cached = browseRepository.cachedArtist(s.browseId)
                if (cached != null) emitArtist(cached) else loadArtist(s.browseId, false)
            }
        }
    }

    /** Refresh button: force refetch current screen (search handled by caller). */
    fun refresh(force: Boolean = true) {
        when (val s = screen) {
            is Screen.Home -> loadHome(force, s.category)
            is Screen.Album -> loadAlbum(s.browseId, force)
            is Screen.Artist -> loadArtist(s.browseId, force)
            is Screen.Search -> redraw()
        }
    }

    fun cancel() {
        loadJob?.cancel()
        loadJob = null
    }

    private fun loadHome(forceRefresh: Boolean, category: String) {
        loadJob?.cancel()
        if (category == OnlineBrowseRepository.CATEGORY_LIBRARY && !isLoggedIn()) {
            onLoading(false)
            if (screen == Screen.Home(category)) emitHome(OnlineHomeResult(emptyList()), category)
            return
        }
        onLoading(true)
        loadJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                ensureNetwork()
                browseRepository.home(forceRefresh, category)
            }
            onLoading(false)
            if (screen != Screen.Home(category)) return@launch
            if (result.shelves.isEmpty()) {
                val err = result.error
                    ?: if (category == OnlineBrowseRepository.CATEGORY_LIBRARY) OnlineBrowseError.EMPTY_LIBRARY else null
                onMessage(homeErrorMessage(category, err))
                emitHome(OnlineHomeResult(emptyList()), category)
            } else {
                emitHome(result, category)
            }
        }
    }

    private fun loadAlbum(browseId: String, forceRefresh: Boolean) {
        loadJob?.cancel()
        onLoading(true)
        loadJob = scope.launch {
            val detail = withContext(Dispatchers.IO) {
                ensureNetwork()
                browseRepository.album(browseId, forceRefresh)
            }
            onLoading(false)
            if (screen != Screen.Album(browseId)) return@launch
            if (detail == null) {
                onMessage("Detail album tidak dapat dimuat")
                emitNonHome(emptyList(), "Album", canGoBack())
            } else {
                emitAlbum(detail)
            }
        }
    }

    private fun loadArtist(browseId: String, forceRefresh: Boolean) {
        loadJob?.cancel()
        onLoading(true)
        loadJob = scope.launch {
            val detail = withContext(Dispatchers.IO) {
                ensureNetwork()
                browseRepository.artist(browseId, forceRefresh)
            }
            onLoading(false)
            if (screen != Screen.Artist(browseId)) return@launch
            if (detail == null) {
                onMessage("Detail artis tidak dapat dimuat")
                emitNonHome(emptyList(), "Artis", canGoBack())
            } else {
                emitArtist(detail)
            }
        }
    }

    private fun canGoBack(): Boolean = backStack.isNotEmpty()

    private fun homeErrorMessage(category: String, error: OnlineBrowseError?): String = when (error) {
        OnlineBrowseError.NETWORK_TIMEOUT -> "Koneksi ke YouTube Music timeout. Periksa jaringan lalu coba lagi."
        OnlineBrowseError.AUTH_REJECTED -> "Sesi login YouTube Music ditolak (401). Silakan login ulang."
        OnlineBrowseError.NETWORK -> "Tidak ada koneksi ke YouTube Music. Periksa jaringan lalu coba lagi."
        OnlineBrowseError.EMPTY_LIBRARY -> "Belum ada playlist di Pustaka akun ini."
        OnlineBrowseError.UNKNOWN, null -> when (category) {
            OnlineBrowseRepository.CATEGORY_LIBRARY -> "Pustaka YouTube Music tidak dapat dimuat"
            else -> "Beranda YouTube Music tidak dapat dimuat"
        }
    }

    private fun emitHome(result: OnlineHomeResult, category: String) {
        val isLibrary = category == OnlineBrowseRepository.CATEGORY_LIBRARY
        val rows = when {
            isLibrary && !isLoggedIn() -> listOf(BrowserRow.OnlineLoginPromptRow)
            else -> result.shelves.map { BrowserRow.OnlineShelfRow(it) }
        }
        onCategoryChanged(category)
        onContent(rows, if (isLibrary) LIBRARY_TITLE else HOME_TITLE, false)
    }

    private fun emitNonHome(rows: List<BrowserRow>, title: String, canGoBack: Boolean = false) {
        onCategoryChanged(null)
        onContent(rows, title, canGoBack)
    }

    private fun emitAlbum(detail: OnlineAlbumDetail) {
        val rows = buildList {
            add(BrowserRow.OnlineAlbumHeaderRow(detail))
            if (detail.tracks.isNotEmpty()) {
                add(BrowserRow.OnlineSectionRow("${detail.tracks.size} Track"))
                detail.tracks.forEach { add(BrowserRow.OnlineRow(it)) }
            }
        }
        emitNonHome(rows, detail.title, canGoBack())
    }

    private fun emitArtist(detail: OnlineArtistDetail) {
        val rows = buildList {
            add(BrowserRow.OnlineArtistHeaderRow(detail))
            if (detail.topSongs.isNotEmpty()) {
                add(BrowserRow.OnlineSectionRow("Top Songs"))
                detail.topSongs.forEach { add(BrowserRow.OnlineRow(it)) }
            }
            if (detail.albums.isNotEmpty()) {
                add(BrowserRow.OnlineShelfRow(OnlineHomeShelf("Albums & Singles", detail.albums)))
            }
        }
        emitNonHome(rows, detail.name, canGoBack())
    }

    companion object {
        const val KIND_SONGS = "songs"
        const val KIND_ALBUMS = "albums"
        const val KIND_ARTISTS = "artists"
        const val HOME_TITLE = "Rova Online"
        const val LIBRARY_TITLE = "Pustaka"
    }
}
