package id.rovadap.player.ui.online

import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.PopupMenu
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import id.rovadap.core.online.NetworkStatus
import id.rovadap.core.online.OnlineBrowseRepository
import id.rovadap.core.online.OnlineNetworkGuard
import id.rovadap.core.online.OnlineSearchRepository
import id.rovadap.core.online.OnlineShelfItem
import id.rovadap.core.online.OnlineTrack
import id.rovadap.core.online.ShelfItemType
import id.rovadap.player.R
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.FragmentOnlineBinding
import id.rovadap.player.ui.browser.BrowserAdapter
import id.rovadap.player.ui.browser.BrowserRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OnlineFragment : Fragment() {

    private var _binding: FragmentOnlineBinding? = null
    private val binding get() = _binding!!

    private val app by lazy { requireActivity().application as RovaDapApp }
    private val searchRepo = OnlineSearchRepository()
    private val onlinePool = RecyclerView.RecycledViewPool()

    private var filterMode = "songs" // songs, albums, artists
    private var controller: OnlineBrowseController? = null
    private var searchMode = false
    private var category: String = OnlineBrowseRepository.CATEGORY_HOME
    private var lastAuthLoggedIn = false

    private val adapter by lazy {
        BrowserAdapter(
            onFolderClick = {},
            onTrackClick = {},
            onOnlineTrackClick = { track -> playTrack(track) },
            onOnlineTrackMoreClick = { track, anchor -> showTrackMenu(track, anchor) },
            albumArtCache = app.albumArtCache,
            onOnlineShelfItemClick = { item -> handleShelfItemClick(item) },
            onOnlineShelfItemMore = { item, anchor -> showTrackMenu(item.toOnlineTrack(), anchor) },
            onOnlinePlayAll = { tracks -> playAll(tracks, shuffle = false) },
            onOnlineShuffle = { tracks -> playAll(tracks, shuffle = true) },
            sharedOnlinePool = onlinePool,
            onOnlineLoginClick = {
                YouTubeLoginHelper.showLoginOptionsDialog(requireContext(), app) { onAuthChanged() }
            },
            thumbnailLoader = app.onlineThumbnailLoader
        )
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentOnlineBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.rvResults.layoutManager = LinearLayoutManager(requireContext())
        binding.rvResults.adapter = adapter
        binding.rvResults.setItemAnimator(null)
        binding.rvResults.setRecycledViewPool(onlinePool)

        val browseController = OnlineBrowseController(
            browseRepository = app.onlineBrowseRepository,
            scope = viewLifecycleOwner.lifecycleScope,
            ensureNetwork = { app.dapRootOptimizer.ensureNetworkAliveForOnline() },
            onLoading = { loading ->
                binding.progress.visibility = if (loading) View.VISIBLE else View.GONE
            },
            onContent = { rows, title, canGoBack -> renderContent(rows, title, canGoBack) },
            onMessage = { msg -> Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show() },
            onCategoryChanged = { cat -> onCategoryChanged(cat) },
            isLoggedIn = { YouTubeLoginHelper.isLoggedIn(app) }
        )
        controller = browseController

        // Header actions
        binding.btnOnlineAccount.setOnClickListener {
            YouTubeLoginHelper.showAccountDialog(requireContext(), app) { onAuthChanged() }
        }
        binding.btnOnlineSearchIcon.setOnClickListener { enterSearchMode() }
        binding.btnOnlineRefresh.setOnClickListener {
            if (searchMode && !binding.etSearch.text.isNullOrBlank()) {
                doSearch()
            } else {
                controller?.refresh(force = true)
            }
        }
        binding.btnOnlineBack.setOnClickListener { controller?.navigateBack() }

        // Collapsible search bar
        binding.btnSearchBack.setOnClickListener { exitSearchMode() }
        binding.btnSearchClear.setOnClickListener {
            binding.etSearch.setText("")
            if (controller?.isHome() == false) controller?.showHome(forceRefresh = false, category = category)
        }
        binding.btnSearch.setOnClickListener { doSearch() }
        binding.etSearch.setOnEditorActionListener { _, _, _ -> doSearch(); true }
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (s.isNullOrBlank()) {
                    // Clear -> return to cached Home without refetching.
                    if (controller?.isHome() == false) {
                        controller?.showHome(forceRefresh = false, category = category)
                    }
                }
            }
        })
        binding.chipSongs.setOnClickListener { filterMode = "songs"; doSearch() }
        binding.chipAlbums.setOnClickListener { filterMode = "albums"; doSearch() }
        binding.chipArtists.setOnClickListener { filterMode = "artists"; doSearch() }

        // Home category sub-tabs
        binding.tabAll.setOnClickListener { switchCategory(OnlineBrowseRepository.CATEGORY_HOME) }
        binding.tabNewReleases.setOnClickListener { switchCategory(OnlineBrowseRepository.CATEGORY_NEW_RELEASES) }
        binding.tabCharts.setOnClickListener { switchCategory(OnlineBrowseRepository.CATEGORY_CHARTS) }
        binding.tabLibrary.setOnClickListener { switchCategory(OnlineBrowseRepository.CATEGORY_LIBRARY) }

        updateRadioChipUi(app.playerRepository.isRadioAutoQueueEnabled())
        binding.cbRadioAutoQueue.setOnClickListener {
            val next = !app.playerRepository.isRadioAutoQueueEnabled()
            app.playerRepository.setRadioAutoQueueEnabled(next)
            updateRadioChipUi(next)
        }

        searchMode = false
        binding.searchContainer.visibility = View.GONE
        binding.btnOnlineSearchIcon.visibility = View.VISIBLE
        lastAuthLoggedIn = YouTubeLoginHelper.isLoggedIn(app)
        updateAccountUi(lastAuthLoggedIn)
        updateCategoryUi()
        checkNetwork()
        browseController.showHome(forceRefresh = false, category = category)
    }

    private fun enterSearchMode() {
        val b = _binding ?: return
        searchMode = true
        b.searchContainer.visibility = View.VISIBLE
        b.categoryTabs.visibility = View.GONE
        b.btnOnlineSearchIcon.visibility = View.GONE
        b.etSearch.requestFocus()
        b.etSearch.post {
            val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(b.etSearch, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun exitSearchMode() {
        val b = _binding ?: return
        searchMode = false
        b.searchContainer.visibility = View.GONE
        b.btnOnlineSearchIcon.visibility = View.VISIBLE
        b.etSearch.setText("")
        b.etSearch.clearFocus()
        val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(b.etSearch.windowToken, 0)
        controller?.showHome(forceRefresh = false, category = category)
        updateCategoryUi()
    }

    private fun switchCategory(target: String) {
        if (target == category && controller?.isHome() == true) return
        category = target
        updateCategoryUi()
        controller?.selectCategory(target)
    }

    private fun onCategoryChanged(cat: String?) {
        val b = _binding ?: return
        if (cat != null) {
            category = cat
            if (!searchMode) b.categoryTabs.visibility = View.VISIBLE
        } else {
            b.categoryTabs.visibility = View.GONE
        }
        updateCategoryUi()
    }

    private fun updateCategoryUi() {
        val b = _binding ?: return
        val active = ContextCompat.getColor(requireContext(), R.color.accent_online_green)
        val inactive = ContextCompat.getColor(requireContext(), R.color.online_text_muted)
        val isAll = category == OnlineBrowseRepository.CATEGORY_HOME
        val isNew = category == OnlineBrowseRepository.CATEGORY_NEW_RELEASES
        val isCharts = category == OnlineBrowseRepository.CATEGORY_CHARTS
        val isLibrary = category == OnlineBrowseRepository.CATEGORY_LIBRARY
        b.tvTabAll.setTextColor(if (isAll) active else inactive)
        b.tvTabNewReleases.setTextColor(if (isNew) active else inactive)
        b.tvTabCharts.setTextColor(if (isCharts) active else inactive)
        b.tvTabLibrary.setTextColor(if (isLibrary) active else inactive)
        b.tvTabAll.textSize = if (isAll) 12.5f else 12f
        b.tvTabNewReleases.textSize = if (isNew) 12.5f else 12f
        b.tvTabCharts.textSize = if (isCharts) 12.5f else 12f
        b.tvTabLibrary.textSize = if (isLibrary) 12.5f else 12f
        b.indAll.visibility = if (isAll) View.VISIBLE else View.INVISIBLE
        b.indNewReleases.visibility = if (isNew) View.VISIBLE else View.INVISIBLE
        b.indCharts.visibility = if (isCharts) View.VISIBLE else View.INVISIBLE
        b.indLibrary.visibility = if (isLibrary) View.VISIBLE else View.INVISIBLE
    }

    private fun updateRadioChipUi(enabled: Boolean) {
        val b = _binding ?: return
        b.cbRadioAutoQueue.text = if (enabled) "Radio ON" else "Radio OFF"
        b.cbRadioAutoQueue.setBackgroundResource(
            if (enabled) R.drawable.bg_radio_pill_on else R.drawable.bg_radio_pill_off
        )
        b.cbRadioAutoQueue.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (enabled) R.color.accent_online_green else R.color.text_secondary
            )
        )
    }

    private fun updateAccountUi(loggedIn: Boolean) {
        val b = _binding ?: return
        val color = ContextCompat.getColor(
            requireContext(),
            if (loggedIn) R.color.accent_online_green else R.color.online_text_light
        )
        b.btnOnlineAccount.setColorFilter(color)
    }

    private fun onAuthChanged() {
        val loggedIn = YouTubeLoginHelper.isLoggedIn(app)
        lastAuthLoggedIn = loggedIn
        updateAccountUi(loggedIn)
        if (category == OnlineBrowseRepository.CATEGORY_LIBRARY) {
            controller?.showHome(forceRefresh = true, category = category)
        }
    }

    override fun onResume() {
        super.onResume()
        val loggedIn = YouTubeLoginHelper.isLoggedIn(app)
        updateAccountUi(loggedIn)
        if (loggedIn != lastAuthLoggedIn) {
            lastAuthLoggedIn = loggedIn
            if (category == OnlineBrowseRepository.CATEGORY_LIBRARY) {
                controller?.showHome(forceRefresh = true, category = category)
            }
        }
    }

    private fun renderContent(rows: List<BrowserRow>, title: String, canGoBack: Boolean) {
        val b = _binding ?: return
        b.tvOnlineTitle.text = title
        b.btnOnlineBack.visibility = if (canGoBack) View.VISIBLE else View.GONE
        b.rvResults.scrollToPosition(0)
        adapter.submitList(rows)
    }

    private fun checkNetwork() {
        val v = view ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) { OnlineNetworkGuard.check(v.context) }
            val b = _binding ?: return@launch
            when (status) {
                NetworkStatus.OK -> b.tvNetworkBanner.visibility = View.GONE
                NetworkStatus.NO_INTERNET -> {
                    b.tvNetworkBanner.visibility = View.VISIBLE
                    b.tvNetworkBanner.text = "No internet connection"
                }
                NetworkStatus.BLOCKED -> {
                    b.tvNetworkBanner.visibility = View.VISIBLE
                    b.tvNetworkBanner.text = "Network blocked (restricted_networking_mode=1). Check app network permission."
                }
                NetworkStatus.UNKNOWN -> {
                    b.tvNetworkBanner.visibility = View.VISIBLE
                    b.tvNetworkBanner.text = "Network status unknown"
                }
            }
        }
    }

    private fun doSearch() {
        val q = binding.etSearch.text?.toString()?.trim().orEmpty()
        if (q.isBlank()) {
            controller?.showHome(forceRefresh = false, category = category)
            return
        }
        val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
        binding.progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val mode = filterMode
            if (mode == "songs") {
                val results = withContext(Dispatchers.IO) {
                    runCatching { app.dapRootOptimizer.ensureNetworkAliveForOnline() }
                    searchRepo.searchSongs(q)
                }
                binding.progress.visibility = View.GONE
                controller?.showSearchResults(q, results)
                if (results.isEmpty()) {
                    Toast.makeText(requireContext(), "No results", Toast.LENGTH_SHORT).show()
                }
            } else {
                val items = withContext(Dispatchers.IO) {
                    runCatching { app.dapRootOptimizer.ensureNetworkAliveForOnline() }
                    if (mode == "albums") searchRepo.searchAlbums(q) else searchRepo.searchArtists(q)
                }
                binding.progress.visibility = View.GONE
                controller?.showSearchShelfItems(
                    q,
                    if (mode == "albums") OnlineBrowseController.KIND_ALBUMS else OnlineBrowseController.KIND_ARTISTS,
                    items
                )
                if (items.isEmpty()) {
                    Toast.makeText(requireContext(), "No results", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun handleShelfItemClick(item: OnlineShelfItem) {
        when (item.type) {
            ShelfItemType.SONG -> playTrack(item.toOnlineTrack())
            ShelfItemType.ALBUM -> controller?.openAlbum(item.browseId)
            ShelfItemType.ARTIST -> controller?.openArtist(item.browseId)
            ShelfItemType.PLAYLIST -> {
                val browseId = item.browseId.ifBlank {
                    item.playlistId.takeIf { it.isNotBlank() }?.let { "VL$it" }.orEmpty()
                }
                controller?.openAlbum(browseId)
            }
        }
    }

    private fun playTrack(track: OnlineTrack) {
        app.playerRepository.playQueue(listOf(track.toAudioTrackItem()), 0)
        Toast.makeText(requireContext(), "Playing: ${track.title}", Toast.LENGTH_SHORT).show()
    }

    private fun playAll(tracks: List<OnlineTrack>, shuffle: Boolean) {
        if (tracks.isEmpty()) return
        val items = tracks.map { it.toAudioTrackItem() }
        val ordered = if (shuffle) items.shuffled() else items
        app.playerRepository.playQueue(ordered, 0)
        Toast.makeText(
            requireContext(),
            if (shuffle) "Acak: ${ordered.first().title}" else "Memutar: ${ordered.first().title}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun playNext(track: OnlineTrack) {
        app.playerRepository.playNext(track.toAudioTrackItem())
        Toast.makeText(requireContext(), "Diputar selanjutnya: ${track.title}", Toast.LENGTH_SHORT).show()
    }

    private fun addToQueue(track: OnlineTrack) {
        app.playerRepository.addToQueue(track.toAudioTrackItem())
        Toast.makeText(requireContext(), "Added to queue: ${track.title}", Toast.LENGTH_SHORT).show()
    }

    private fun startRadio(track: OnlineTrack) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            runCatching { app.dapRootOptimizer.ensureNetworkAliveForOnline() }
        }
        app.playerRepository.startRadio(track.toAudioTrackItem())
        Toast.makeText(requireContext(), "Radio: ${track.title}", Toast.LENGTH_SHORT).show()
    }

    private fun showTrackMenu(track: OnlineTrack, anchor: View) {
        val menu = PopupMenu(requireContext(), anchor)
        menu.menu.add(0, 1, 0, "Putar")
        menu.menu.add(0, 2, 1, "Putar selanjutnya")
        menu.menu.add(0, 3, 2, "Tambahkan ke antrean")
        menu.menu.add(0, 4, 3, "Mulai Radio")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> playTrack(track)
                2 -> playNext(track)
                3 -> addToQueue(track)
                4 -> startRadio(track)
            }
            true
        }
        menu.show()
    }

    override fun onDestroyView() {
        controller?.cancel()
        controller = null
        super.onDestroyView()
        _binding = null
    }
}
