package id.rovadap.player.ui.browser

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import id.rovadap.core.model.AlbumGroup
import id.rovadap.core.model.ArtistGroup
import id.rovadap.core.model.AudioPlaylist
import id.rovadap.core.model.MusicFolder
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.FragmentFolderBrowserBinding
import id.rovadap.player.ui.MainActivity
import id.rovadap.player.ui.playlist.PlaylistDialogHelper
import id.rovadap.player.ui.track.TrackMenuHelper
import kotlinx.coroutines.launch

class FolderBrowserFragment : Fragment() {

    private var _binding: FragmentFolderBrowserBinding? = null
    private val binding get() = _binding!!

    private val viewModel: FolderBrowserViewModel by viewModels()
    private lateinit var adapter: BrowserAdapter
    private val app by lazy { requireActivity().application as RovaDapApp }

    private val linearLayoutManager by lazy { LinearLayoutManager(requireContext()) }
    private val gridLayoutManager by lazy { GridLayoutManager(requireContext(), 2) }

    private fun setGridMode(enabled: Boolean) {
        val target = if (enabled) gridLayoutManager else linearLayoutManager
        if (binding.rvBrowser.layoutManager !== target) {
            binding.rvBrowser.layoutManager = target
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionStateAndLoad()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentFolderBrowserBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = BrowserAdapter(
            onFolderClick = { folder -> viewModel.openFolder(folder.path) },
            onFolderLongClick = { folder -> showFolderOptionsDialog(folder) },
            onPlaylistClick = { playlist -> viewModel.openPlaylist(playlist) },
            onPlaylistMoreClick = { playlist, anchor -> showPlaylistMenu(playlist, anchor) },
            onAlbumClick = { album -> viewModel.openAlbum(album) },
            onAlbumMoreClick = { album, anchor -> showAlbumMenu(album, anchor) },
            onArtistClick = { artist -> viewModel.openArtist(artist) },
            onArtistMoreClick = { artist, anchor -> showArtistMenu(artist, anchor) },
            onTrackClick = { row ->
                viewModel.playTrackAt(row.trackIndexInFolder)
                (activity as? MainActivity)?.openPlayerTab()
            },
            onTrackMoreClick = { row, anchor -> showTrackMenu(row, anchor) },
            albumArtCache = app.albumArtCache
        )

        binding.rvBrowser.layoutManager = linearLayoutManager
        binding.rvBrowser.adapter = adapter

        binding.btnFolderUp.setOnClickListener { viewModel.navigateUp() }
        binding.btnGrantPermission.setOnClickListener { requestAudioStoragePermissions() }
        binding.btnGrantAllFiles.setOnClickListener { openAllFilesAccessSettings() }
        binding.btnDisableBatteryOpt.setOnClickListener { requestIgnoreBatteryOptimizations() }
        binding.btnNewPlaylist.setOnClickListener {
            PlaylistDialogHelper.showCreatePlaylistDialog(requireContext(), app.playlistRepository)
        }

        binding.btnClearSearch.setOnClickListener {
            binding.etSearch.setText("")
        }
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                binding.btnClearSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
                viewModel.setSearchQuery(query)
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { renderState(it) }
            }
        }

        updatePermissionStateAndLoad()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStateAndLoad()
    }

    private fun renderState(state: FolderBrowserUiState) {
        binding.progressScan.visibility = if (state.isLoading) View.VISIBLE else View.GONE

        if (binding.chipGroupRoots.childCount != state.roots.size) {
            binding.chipGroupRoots.removeAllViews()
            state.roots.forEach { root ->
                val chip = Chip(requireContext()).apply {
                    text = root.label
                    isCheckable = true
                    isChecked = root.path == state.selectedRootPath
                    setOnClickListener { viewModel.selectRoot(root) }
                }
                binding.chipGroupRoots.addView(chip)
            }
        } else {
            for (i in 0 until binding.chipGroupRoots.childCount) {
                val chip = binding.chipGroupRoots.getChildAt(i) as? Chip ?: continue
                val root = state.roots.getOrNull(i) ?: continue
                chip.isChecked = root.path == state.selectedRootPath
            }
        }

        val isPlaylistsRoot = state.selectedRootPath == FolderBrowserViewModel.PLAYLISTS_ROOT &&
            state.activePlaylist == null
        binding.btnNewPlaylist.visibility = if (isPlaylistsRoot) View.VISIBLE else View.GONE

        val searchResults = state.searchResults
        if (searchResults != null) {
            setGridMode(false)
            binding.tvCurrentPath.text = "Search: \"${state.searchQuery}\" (${searchResults.size} tracks)"
            binding.btnFolderUp.visibility = View.VISIBLE
            val rows = searchResults.mapIndexed { idx, track -> BrowserRow.TrackRow(track, idx) }
            adapter.submitList(rows)
            binding.tvEmptyFolder.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            return
        }

        if (isPlaylistsRoot) {
            setGridMode(false)
            binding.tvCurrentPath.text = "Saved Playlists (${state.playlists.size})"
            binding.btnFolderUp.visibility = View.INVISIBLE
            val rows = state.playlists.map { BrowserRow.PlaylistRow(it) }
            adapter.submitList(rows)
            binding.tvEmptyFolder.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            return
        }

        // Metadata-grouped views: Albums, Singles, Artists
        if (state.activeAlbum == null && state.activeArtist == null) {
            when (state.selectedRootPath) {
                FolderBrowserViewModel.ALBUMS_ROOT -> {
                    setGridMode(true)
                    val albums = state.groupedLibrary.albums
                    binding.tvCurrentPath.text = "Albums (${albums.size})"
                    binding.btnFolderUp.visibility = View.INVISIBLE
                    adapter.submitList(albums.map { BrowserRow.AlbumCardRow(it) })
                    binding.tvEmptyFolder.visibility = if (albums.isEmpty() && !state.isLoading) View.VISIBLE else View.GONE
                    return
                }
                FolderBrowserViewModel.SINGLES_ROOT -> {
                    setGridMode(true)
                    val singles = state.groupedLibrary.singles
                    binding.tvCurrentPath.text = "Singles (${singles.size})"
                    binding.btnFolderUp.visibility = View.INVISIBLE
                    adapter.submitList(singles.map { BrowserRow.AlbumCardRow(it) })
                    binding.tvEmptyFolder.visibility = if (singles.isEmpty() && !state.isLoading) View.VISIBLE else View.GONE
                    return
                }
                FolderBrowserViewModel.ARTISTS_ROOT -> {
                    setGridMode(false)
                    val artists = state.groupedLibrary.artists
                    binding.tvCurrentPath.text = "Artists (${artists.size})"
                    binding.btnFolderUp.visibility = View.INVISIBLE
                    adapter.submitList(artists.map { BrowserRow.ArtistRow(it) })
                    binding.tvEmptyFolder.visibility = if (artists.isEmpty() && !state.isLoading) View.VISIBLE else View.GONE
                    return
                }
            }
        }

        // Artist drill-down: show Artist's Albums/Singles at top + all Artist tracks below
        if (state.activeArtist != null && state.activeAlbum == null) {
            setGridMode(false)
            val artist = state.activeArtist
            binding.tvCurrentPath.text = "Artist: ${artist.artistName} (${artist.tracks.size} tracks)"
            binding.btnFolderUp.visibility = View.VISIBLE
            val rows = buildList {
                state.activeArtistReleases.forEach { add(BrowserRow.AlbumRow(it)) }
                artist.tracks.forEachIndexed { idx, track -> add(BrowserRow.TrackRow(track, idx)) }
            }
            adapter.submitList(rows)
            binding.tvEmptyFolder.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            return
        }

        setGridMode(false)
        val contents = state.contents
        binding.tvCurrentPath.text = contents?.currentPath ?: ""
        binding.btnFolderUp.visibility = if (contents?.parentPath != null) View.VISIBLE else View.INVISIBLE

        if (contents != null) {
            val rows = buildList {
                contents.subFolders.forEach { add(BrowserRow.FolderRow(it)) }
                contents.tracks.forEachIndexed { idx, track ->
                    add(BrowserRow.TrackRow(track, idx))
                }
            }
            adapter.submitList(rows)
            binding.tvEmptyFolder.visibility = if (rows.isEmpty() && !state.isLoading) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
    }

    private fun showAlbumMenu(album: AlbumGroup, anchor: View) {
        val menu = PopupMenu(requireContext(), anchor)
        menu.menu.add(0, 1, 0, if (album.isSingle) "Putar Single" else "Putar Album")
        menu.menu.add(0, 2, 1, "Tambahkan ke antrean")
        menu.menu.add(0, 3, 2, "Tambahkan ke daftar putar")
        menu.menu.add(0, 4, 3, "Lebih banyak oleh artis")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    viewModel.playTracks(album.tracks, 0)
                    (activity as? MainActivity)?.openPlayerTab()
                }
                2 -> {
                    app.playerRepository.addTracksToQueue(album.tracks)
                    Toast.makeText(requireContext(), "Ditambahkan ke antrean", Toast.LENGTH_SHORT).show()
                }
                3 -> PlaylistDialogHelper.showAddTracksToPlaylistDialog(
                    requireContext(),
                    app.playlistRepository,
                    album.tracks
                )
                4 -> viewModel.openMoreByArtist(album.artistName)
            }
            true
        }
        menu.show()
    }

    private fun showArtistMenu(artist: ArtistGroup, anchor: View) {
        val menu = PopupMenu(requireContext(), anchor)
        menu.menu.add(0, 1, 0, "Putar Semua oleh ${artist.artistName}")
        menu.menu.add(0, 2, 1, "Tambahkan ke antrean")
        menu.menu.add(0, 3, 2, "Tambahkan ke daftar putar")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    viewModel.playTracks(artist.tracks, 0)
                    (activity as? MainActivity)?.openPlayerTab()
                }
                2 -> {
                    app.playerRepository.addTracksToQueue(artist.tracks)
                    Toast.makeText(requireContext(), "Ditambahkan ke antrean", Toast.LENGTH_SHORT).show()
                }
                3 -> PlaylistDialogHelper.showAddTracksToPlaylistDialog(
                    requireContext(),
                    app.playlistRepository,
                    artist.tracks
                )
            }
            true
        }
        menu.show()
    }

    private fun showTrackMenu(row: BrowserRow.TrackRow, anchor: View) {
        val activePlaylist = viewModel.uiState.value.activePlaylist
        TrackMenuHelper.showTrackMenu(
            anchor = anchor,
            context = requireContext(),
            app = app,
            track = row.track,
            scope = viewLifecycleOwner.lifecycleScope,
            currentListTracks = viewModel.currentDisplayedTracks(),
            activePlaylist = activePlaylist,
            playlistTrackIndex = row.trackIndexInFolder,
            onPlayNow = { viewModel.playTrackAt(row.trackIndexInFolder) },
            onPlayAlbum = { viewModel.playAlbumFrom(row.track) },
            onMoreByArtist = { viewModel.openMoreByArtist(row.track.artist) },
            onDeleted = { viewModel.onTrackDeleted(row.track) }
        )
    }

    private fun showPlaylistMenu(playlist: AudioPlaylist, anchor: View) {
        val menu = PopupMenu(requireContext(), anchor)
        menu.menu.add(0, 1, 0, "Play Playlist")
        menu.menu.add(0, 2, 1, "Rename")
        menu.menu.add(0, 3, 2, "Delete")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    viewModel.playPlaylist(playlist)
                    (activity as? MainActivity)?.openPlayerTab()
                }
                2 -> PlaylistDialogHelper.showRenamePlaylistDialog(
                    requireContext(),
                    app.playlistRepository,
                    playlist
                )
                3 -> app.playlistRepository.deletePlaylist(playlist.id)
            }
            true
        }
        menu.show()
    }

    private fun showFolderOptionsDialog(folder: MusicFolder) {
        viewLifecycleOwner.lifecycleScope.launch {
            val tracks = viewModel.loadFolderTracksForPlaylist(folder.path)
            if (!isAdded) return@launch
            if (tracks.isEmpty()) {
                Toast.makeText(requireContext(), "No direct audio tracks in ${folder.name}", Toast.LENGTH_SHORT).show()
                return@launch
            }
            PlaylistDialogHelper.showAddTracksToPlaylistDialog(
                requireContext(),
                app.playlistRepository,
                tracks
            )
        }
    }

    private fun updatePermissionStateAndLoad() {
        val hasAudioPerm = hasBasicAudioPermission()
        val hasAllFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

        binding.cardPermission.visibility = if (!hasAudioPerm || !hasAllFiles) View.VISIBLE else View.GONE
        binding.btnGrantPermission.visibility = if (!hasAudioPerm) View.VISIBLE else View.GONE
        binding.btnGrantAllFiles.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !hasAllFiles) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val pm = requireContext().getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isIgnoringBattery = pm?.isIgnoringBatteryOptimizations(requireContext().packageName) == true
        binding.cardBatteryOpt.visibility = if (!isIgnoringBattery) View.VISIBLE else View.GONE

        if (hasAudioPerm || hasAllFiles) {
            viewModel.refreshRootsAndOpenDefault()
        }
    }

    private fun hasBasicAudioPermission(): Boolean {
        val ctx = requireContext()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestAudioStoragePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.READ_MEDIA_AUDIO
            perms += Manifest.permission.POST_NOTIFICATIONS
        } else {
            perms += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${requireContext().packageName}")
                )
                startActivity(intent)
            } catch (_: Throwable) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${requireContext().packageName}")
            )
            startActivity(intent)
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    fun handleBackPress(): Boolean {
        return viewModel.navigateUp()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
