package id.rovadap.player.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import id.rovadap.core.audio.device.UsbDacEvent
import id.rovadap.player.R
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.ActivityMainBinding
import id.rovadap.player.ui.browser.FolderBrowserFragment
import id.rovadap.player.ui.dsp.DspFragment
import id.rovadap.player.ui.online.OnlineFragment
import id.rovadap.player.ui.player.NowPlayingFragment
import id.rovadap.player.ui.update.AppUpdateDialogHelper
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private enum class ActiveTab { FOLDERS, PLAYER, DSP, ONLINE }

    private lateinit var binding: ActivityMainBinding
    private val app by lazy { application as RovaDapApp }

    private var activeTab: ActiveTab = ActiveTab.FOLDERS
    private var lastMiniArtKey: String? = null
    private lateinit var updateDialogHelper: AppUpdateDialogHelper

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updateDialogHelper.onInstallPermissionResult()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        updateDialogHelper = AppUpdateDialogHelper(this, installPermissionLauncher)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragmentContainer, FolderBrowserFragment(), TAG_FOLDERS)
                .commit()
            requestNotificationPermissionIfNeeded()
            updateDialogHelper.autoCheckIfDue()
        }

        binding.btnTabFolders.setOnClickListener { openFoldersTab() }
        binding.btnTabPlayer.setOnClickListener { openPlayerTab() }
        binding.btnTabDsp.setOnClickListener { openDspTab() }
        binding.btnTabOnline.setOnClickListener { openOnlineTab() }
        binding.btnAppSettings.setOnClickListener { updateDialogHelper.showUpdateSettingsDialog() }
        binding.miniPlayerBar.setOnClickListener { openPlayerTab() }
        binding.btnMiniPlayPause.setOnClickListener { app.playerRepository.togglePlayPause() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeTab != ActiveTab.FOLDERS) {
                    openFoldersTab()
                    return
                }
                val browser = supportFragmentManager.findFragmentByTag(TAG_FOLDERS) as? FolderBrowserFragment
                if (browser != null && browser.handleBackPress()) {
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.playerRepository.uiState.collect { state ->
                        val track = state.currentTrack
                        if (track != null && activeTab != ActiveTab.PLAYER) {
                            binding.miniPlayerBar.visibility = View.VISIBLE
                            binding.tvMiniTitle.text = track.title
                            val tech = state.technicalInfo
                            binding.tvMiniMeta.text =
                                "${tech.format} • ${tech.formattedSampleRate()} • ${tech.formattedOutputLabel()}"
                            binding.btnMiniPlayPause.setImageResource(
                                if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                            )
                            loadMiniAlbumArt(track.filePath, track.album, track.artworkUri)
                        } else {
                            binding.miniPlayerBar.visibility = View.GONE
                        }
                    }
                }
                launch {
                    app.playerRepository.usbDacEvents.collect { event ->
                        when (event) {
                            is UsbDacEvent.Connected -> Toast.makeText(
                                this@MainActivity,
                                "USB DAC connected: ${event.deviceName} (${event.summary})",
                                Toast.LENGTH_SHORT
                            ).show()
                            UsbDacEvent.Disconnected -> Toast.makeText(
                                this@MainActivity,
                                "USB DAC disconnected — playback paused",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        app.playerRepository.connect()
        app.playerRepository.setUiTickerActive(true)
    }

    override fun onStop() {
        app.playerRepository.setUiTickerActive(false)
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) {
            app.playerRepository.disconnect()
        }
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun loadMiniAlbumArt(filePath: String?, album: String?, artworkUri: String?) {
        val remoteUrl = artworkUri?.takeIf { it.isNotBlank() }?.let { id.rovadap.core.scanner.normalizeArtworkUrl(it) }
        val key = if (remoteUrl != null) "remote|$remoteUrl" else "${filePath.orEmpty()}|${album.orEmpty()}"
        if (key == lastMiniArtKey) return
        lastMiniArtKey = key
        if (remoteUrl != null) {
            app.albumArtCache.peekRemoteArt(remoteUrl, 144)?.let { binding.ivMiniArt.setImageBitmap(it); return }
            binding.ivMiniArt.setImageDrawable(null)
            lifecycleScope.launch {
                val bitmap = app.albumArtCache.loadRemoteArt(artworkUri ?: "", 144)
                if (lastMiniArtKey == key && !isDestroyed) binding.ivMiniArt.setImageBitmap(bitmap)
            }
            return
        }
        if (filePath.isNullOrBlank()) {
            binding.ivMiniArt.setImageDrawable(null)
            return
        }
        app.albumArtCache.peek(filePath, 144, album)?.let { binding.ivMiniArt.setImageBitmap(it); return }
        binding.ivMiniArt.setImageDrawable(null)
        lifecycleScope.launch {
            val bitmap = app.albumArtCache.loadAlbumArt(filePath, 144, album)
            if (lastMiniArtKey == key && !isDestroyed) binding.ivMiniArt.setImageBitmap(bitmap)
        }
    }

    fun openFoldersTab() {
        switchTab(ActiveTab.FOLDERS, TAG_FOLDERS) { FolderBrowserFragment() }
    }

    fun openPlayerTab() {
        switchTab(ActiveTab.PLAYER, TAG_PLAYER) { NowPlayingFragment() }
    }

    fun openDspTab() {
        switchTab(ActiveTab.DSP, TAG_DSP) { DspFragment() }
    }

    fun openOnlineTab() {
        switchTab(ActiveTab.ONLINE, TAG_ONLINE) { OnlineFragment() }
    }

    private fun switchTab(tab: ActiveTab, targetTag: String, factory: () -> Fragment) {
        activeTab = tab
        updateTabColors()
        if (tab == ActiveTab.PLAYER) {
            binding.miniPlayerBar.visibility = View.GONE
        }

        val fm = supportFragmentManager
        val tags = listOf(TAG_FOLDERS, TAG_PLAYER, TAG_DSP, TAG_ONLINE)
        fm.beginTransaction().apply {
            for (tag in tags) {
                val existing = fm.findFragmentByTag(tag)
                if (tag == targetTag) {
                    if (existing != null) {
                        show(existing)
                    } else {
                        add(R.id.fragmentContainer, factory(), targetTag)
                    }
                } else if (existing != null) {
                    hide(existing)
                }
            }
        }.commit()
    }

    private fun updateTabColors() {
        val activeColor = ContextCompat.getColor(this, R.color.accent_gold)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        binding.btnTabFolders.setTextColor(if (activeTab == ActiveTab.FOLDERS) activeColor else inactiveColor)
        binding.btnTabPlayer.setTextColor(if (activeTab == ActiveTab.PLAYER) activeColor else inactiveColor)
        binding.btnTabDsp.setTextColor(if (activeTab == ActiveTab.DSP) activeColor else inactiveColor)
        binding.btnTabOnline.setTextColor(if (activeTab == ActiveTab.ONLINE) activeColor else inactiveColor)
    }

    companion object {
        private const val TAG_FOLDERS = "tab_folders"
        private const val TAG_PLAYER = "tab_player"
        private const val TAG_DSP = "tab_dsp"
        private const val TAG_ONLINE = "tab_online"
    }
}
