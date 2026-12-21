package id.rovadap.player.ui.dap

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import id.rovadap.core.audio.controller.SleepTimerController
import id.rovadap.core.audio.device.UsbDacEvent
import id.rovadap.core.audio.pipeline.DspEngineHolder
import id.rovadap.core.dap.HoldToExitStateMachine
import id.rovadap.core.dap.HomeLauncherLockHelper
import id.rovadap.core.dap.VolumeKeyDirection
import id.rovadap.core.dap.VolumeKeyGestureDetector
import id.rovadap.core.dap.VolumeSkipAction
import id.rovadap.core.model.PlaybackUiState
import id.rovadap.core.model.RepeatMode
import id.rovadap.core.scanner.TrackTitleCleaner
import id.rovadap.player.R
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.ActivityDapModeBinding
import id.rovadap.player.ui.TimeFormatter
import id.rovadap.player.ui.player.SleepTimerDialogHelper
import id.rovadap.player.ui.usb.UsbReceiverActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Minimalist pure-black Dedicated DAP Mode UI with:
 * - Full Immersive Mode & optional Lockscreen display
 * - Home Launcher Lock (via disabled-by-default DapHomeAlias + Lock Task)
 * - 3-second Hold-to-Exit safety mechanism
 * - Pocket Lock touch guard
 * - Hardware Volume Up/Down long-press (> 450ms) Next/Prev track skip
 * - Opt-in Root Optimizer lifecycle (apply on enter, guaranteed rollback on exit)
 */
class DapModeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDapModeBinding
    private val app by lazy { application as RovaDapApp }
    private lateinit var audioManager: AudioManager

    private val handler = Handler(Looper.getMainLooper())
    private val exitHoldMachine = HoldToExitStateMachine(3_000L)
    private val unlockPocketMachine = HoldToExitStateMachine(1_000L)
    private val volumeGestureDetector = VolumeKeyGestureDetector(longPressThresholdMs = 450L)

    private var isUserSeeking = false
    private var isExitingDap = false
    private var lastElapsedSec = -1L
    private var lastDurationSec = -1L
    private var lastPlayingState: Boolean? = null
    private var lastLoadedArtPath: String? = null
    private var ensuredOnlineNetwork = false

    private val exitHoldTick = object : Runnable {
        override fun run() {
            if (!exitHoldMachine.isPressed) return
            val res = exitHoldMachine.onTick(System.currentTimeMillis())
            binding.progressExitHold.progress = (res.progress * 100).toInt().coerceIn(0, 100)
            if (res.completed) {
                binding.btnExitDapHold.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                exitDapModeSafely()
            } else {
                handler.postDelayed(this, 40L)
            }
        }
    }

    private val unlockPocketTick = object : Runnable {
        override fun run() {
            if (!unlockPocketMachine.isPressed) return
            val res = unlockPocketMachine.onTick(System.currentTimeMillis())
            if (res.completed) {
                binding.btnUnlockPocket.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                binding.pocketLockOverlay.visibility = View.GONE
                unlockPocketMachine.onRelease()
            } else {
                handler.postDelayed(this, 50L)
            }
        }
    }

    private val volumeHoldTimeoutRunnable = Runnable {
        val action = volumeGestureDetector.checkHoldExpired(System.currentTimeMillis())
        if (action != VolumeSkipAction.NONE) {
            binding.dapContentRoot.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            when (action) {
                VolumeSkipAction.NEXT_TRACK -> app.playerRepository.skipToNext()
                VolumeSkipAction.PREVIOUS_TRACK -> app.playerRepository.skipToPrevious()
                VolumeSkipAction.NONE -> Unit
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDapModeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val settings = app.dapSettingsRepository.current()

        if (settings.showOnLockScreen) {
            setShowWhenLocked(true)
        }
        applyImmersiveMode()

        // Isolate navigation via disabled-by-default HOME alias + Lock Task when enabled
        if (settings.enableLauncherLock) {
            HomeLauncherLockHelper.setHomeAliasEnabled(this, true)
            HomeLauncherLockHelper.tryStartLockTask(this)
        }

        // Warm the shared library cache in the background so Library/Queue opens instantly
        lifecycleScope.launch {
            runCatching { app.loadAllLibraryTracks() }
        }

        // Apply opt-in Root Optimizer safely on IO thread (no-op if all Root toggles are OFF)
        val hasOnline = app.playerRepository.uiState.value.queue.any { it.uriString.startsWith("rovadap-ytm://") }
        lifecycleScope.launch(Dispatchers.IO) {
            app.dapRootOptimizer.applyOnEnterDapMode(
                settings = settings,
                appPackage = packageName,
                pid = Process.myPid(),
                dapHomeComponent = "$packageName/${HomeLauncherLockHelper.HOME_ALIAS_CLASS}",
                keepNetworkAlive = hasOnline
            )
        }

        // Block Back button from leaving DAP Mode accidentally; only 3s Exit button exits
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.pocketLockOverlay.visibility != View.VISIBLE) {
                    Toast.makeText(
                        this@DapModeActivity,
                        "Tahan tombol Exit 3 detik untuk keluar DAP Mode",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })

        setupControls()
        observeState()
        updateVolumeDisplay()
    }

    override fun onStart() {
        super.onStart()
        app.playerRepository.connect()
        app.playerRepository.setUiTickerActive(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    override fun onStop() {
        app.playerRepository.setUiTickerActive(false)
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (!isExitingDap && isFinishing) {
            HomeLauncherLockHelper.setHomeAliasEnabled(this, false)
            HomeLauncherLockHelper.tryStopLockTask(this)
        }
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> VolumeKeyDirection.UP
            KeyEvent.KEYCODE_VOLUME_DOWN -> VolumeKeyDirection.DOWN
            else -> return super.dispatchKeyEvent(event)
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0 && volumeGestureDetector.onKeyDown(direction, event.eventTime)) {
                    handler.removeCallbacks(volumeHoldTimeoutRunnable)
                    handler.postDelayed(volumeHoldTimeoutRunnable, 460L)
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                handler.removeCallbacks(volumeHoldTimeoutRunnable)
                val wasLongPress = volumeGestureDetector.wasLongPressActive()
                val (action, _) = volumeGestureDetector.onKeyUp(direction, event.eventTime)
                if (action != VolumeSkipAction.NONE) {
                    binding.dapContentRoot.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    when (action) {
                        VolumeSkipAction.NEXT_TRACK -> app.playerRepository.skipToNext()
                        VolumeSkipAction.PREVIOUS_TRACK -> app.playerRepository.skipToPrevious()
                        VolumeSkipAction.NONE -> Unit
                    }
                } else if (!wasLongPress) {
                    // Short press -> normal volume step
                    val adjust = if (direction == VolumeKeyDirection.UP) {
                        AudioManager.ADJUST_RAISE
                    } else {
                        AudioManager.ADJUST_LOWER
                    }
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, adjust, 0)
                    updateVolumeDisplay()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnDapPlayPause.setOnClickListener { app.playerRepository.togglePlayPause() }
        binding.btnDapPrev.setOnClickListener { app.playerRepository.skipToPrevious() }
        binding.btnDapNext.setOnClickListener { app.playerRepository.skipToNext() }
        binding.btnDapShuffle.setOnClickListener { app.playerRepository.toggleShuffle() }
        binding.btnDapRepeat.setOnClickListener { app.playerRepository.cycleRepeatMode() }

        binding.btnVolDown.setOnClickListener {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            updateVolumeDisplay()
        }
        binding.btnVolUp.setOnClickListener {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            updateVolumeDisplay()
        }

        binding.btnDapBypass.setOnClickListener {
            DspEngineHolder.updateConfig { it.copy(bypass = !it.bypass) }
        }
        binding.btnDapDsp.setOnClickListener {
            if (supportFragmentManager.findFragmentByTag(TAG_DSP_DIALOG) == null) {
                DapDspDialogFragment().show(supportFragmentManager, TAG_DSP_DIALOG)
            }
        }
        binding.btnDapSettings.setOnClickListener {
            startActivity(Intent(this, DapSettingsActivity::class.java))
        }
        binding.btnDapQueue.setOnClickListener {
            DapQueueSheetDialog(this, app, lifecycleScope).show()
        }
        binding.btnDapPocketLock.setOnClickListener {
            binding.pocketLockOverlay.visibility = View.VISIBLE
        }
        binding.tvDapTimer.setOnClickListener {
            SleepTimerDialogHelper.show(this)
        }
        binding.tvDapUsbPc.setOnClickListener {
            startActivity(Intent(this, UsbReceiverActivity::class.java))
        }

        binding.btnUnlockPocket.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    unlockPocketMachine.onPressDown(System.currentTimeMillis())
                    handler.removeCallbacks(unlockPocketTick)
                    handler.post(unlockPocketTick)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(unlockPocketTick)
                    unlockPocketMachine.onRelease()
                    true
                }
                else -> false
            }
        }

        binding.btnExitDapHold.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    exitHoldMachine.onPressDown(System.currentTimeMillis())
                    handler.removeCallbacks(exitHoldTick)
                    handler.post(exitHoldTick)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(exitHoldTick)
                    exitHoldMachine.onRelease()
                    binding.progressExitHold.progress = 0
                    true
                }
                else -> false
            }
        }

        binding.seekDap.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvDapElapsed.text = TimeFormatter.formatMs(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                seekBar?.progress?.let { app.playerRepository.seekTo(it.toLong()) }
            }
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.playerRepository.uiState.collect { renderState(it) }
                }
                launch {
                    SleepTimerController.state.collect { timerState ->
                        binding.tvDapTimer.text = if (timerState.isActive) {
                            "⏱ ${TimeFormatter.formatMs(timerState.remainingMs)}"
                        } else {
                            "Timer"
                        }
                    }
                }
                launch {
                    app.playerRepository.usbDacEvents.collect { event ->
                        when (event) {
                            is UsbDacEvent.Connected -> Toast.makeText(
                                this@DapModeActivity,
                                "USB DAC: ${event.deviceName} (${event.summary})",
                                Toast.LENGTH_SHORT
                            ).show()
                            UsbDacEvent.Disconnected -> Toast.makeText(
                                this@DapModeActivity,
                                "USB DAC disconnected — paused",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: PlaybackUiState) {
        val track = state.currentTrack
        val isOnlineActive = track?.uriString?.startsWith("rovadap-ytm://") == true ||
            state.queue.any { it.uriString.startsWith("rovadap-ytm://") }
        if (isOnlineActive && !ensuredOnlineNetwork) {
            ensuredOnlineNetwork = true
            lifecycleScope.launch(Dispatchers.IO) {
                app.dapRootOptimizer.ensureNetworkAliveForOnline()
            }
        }
        val titleText = if (track != null) {
            TrackTitleCleaner.clean(track.title, track.fileName, track.artist)
        } else {
            getString(R.string.no_track_selected)
        }
        val subText = if (track != null) "${track.artist} — ${track.album}" else ""
        if (binding.tvDapTitle.text.toString() != titleText) {
            binding.tvDapTitle.text = titleText
        }
        val pocketText = if (track != null) "$titleText\n$subText" else ""
        if (binding.tvPocketLockTrack.text.toString() != pocketText) {
            binding.tvPocketLockTrack.text = pocketText
        }
        if (binding.tvDapArtistAlbum.text.toString() != subText) {
            binding.tvDapArtistAlbum.text = subText
        }
        loadDapAlbumArtIfNeeded(track?.filePath, track?.album, track?.artworkUri)

        val tech = state.technicalInfo
        val summary = if (tech.sourceLabel != "LOCAL") "${tech.format} • ${tech.sourceLabel} • ${tech.formattedSampleRate()} • ${tech.formattedBitDepth()} • ${tech.formattedBitrate()}" else "${tech.format} • ${tech.formattedSampleRate()} • ${tech.formattedBitDepth()} • ${tech.formattedBitrate()}"
        if (binding.tvDapTechSummary.text.toString() != summary) {
            binding.tvDapTechSummary.text = summary
        }

        val capSuffix = tech.outputCapabilitiesSummary?.let { " ($it)" }.orEmpty()
        val pipeLine = "${tech.pipelineOutputMode.label} • ${tech.formattedOutputLabel()}$capSuffix"
        if (binding.tvDapPipelineAndOutput.text.toString() != pipeLine) {
            binding.tvDapPipelineAndOutput.text = pipeLine
        }

        binding.tvDapDspBadge.text = if (tech.isDspBypassed) "BYPASS" else "DSP ACTIVE"
        binding.btnDapBypass.text = if (tech.isDspBypassed) "Bypass: ON" else "Bypass: OFF"

        if (state.isPlaying != lastPlayingState) {
            lastPlayingState = state.isPlaying
            binding.btnDapPlayPause.setImageResource(
                if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
        }

        binding.btnDapShuffle.text = if (state.isShuffleEnabled) "SHUF ON" else "SHUF OFF"
        binding.btnDapShuffle.setTextColor(
            ContextCompat.getColor(
                this,
                if (state.isShuffleEnabled) R.color.accent_gold else R.color.text_secondary
            )
        )

        binding.btnDapRepeat.text = when (state.repeatMode) {
            RepeatMode.OFF -> "RPT OFF"
            RepeatMode.ALL -> "RPT ALL"
            RepeatMode.ONE -> "RPT ONE"
        }

        val duration = state.durationMs.coerceAtLeast(0L)
        val maxSeek = duration.toInt().coerceAtLeast(1)
        if (binding.seekDap.max != maxSeek) {
            binding.seekDap.max = maxSeek
        }
        if (!isUserSeeking) {
            binding.seekDap.progress = state.positionMs.toInt().coerceIn(0, maxSeek)
            val sec = state.positionMs / 1000L
            if (sec != lastElapsedSec) {
                lastElapsedSec = sec
                binding.tvDapElapsed.text = TimeFormatter.formatMs(state.positionMs)
            }
        }
        val durSec = duration / 1000L
        if (durSec != lastDurationSec) {
            lastDurationSec = durSec
            binding.tvDapDuration.text = TimeFormatter.formatMs(duration)
        }
    }

    private fun loadDapAlbumArtIfNeeded(filePath: String?, album: String?, artworkUri: String? = null) {
        val remoteUrl = artworkUri?.takeIf { it.isNotBlank() }?.let { id.rovadap.core.scanner.normalizeArtworkUrl(it) }
        if (remoteUrl != null) {
            val artKey = "remote|$remoteUrl"
            val cached = app.albumArtCache.peekRemoteArt(remoteUrl, 512)
            if (cached != null) {
                lastLoadedArtPath = artKey
                showDapAlbumArt(cached)
                return
            }
            if (artKey == lastLoadedArtPath) return
            lastLoadedArtPath = artKey
            lifecycleScope.launch {
                val bitmap = app.albumArtCache.loadRemoteArt(artworkUri ?: "", 512)
                if (lastLoadedArtPath == artKey && !isDestroyed) {
                    showDapAlbumArt(bitmap)
                }
            }
            return
        }
        if (filePath.isNullOrBlank()) {
            lastLoadedArtPath = null
            showDapAlbumArt(null)
            return
        }
        val artKey = "$filePath|${album.orEmpty()}"
        val cached = app.albumArtCache.peek(filePath, 512, album)
        if (cached != null) {
            lastLoadedArtPath = artKey
            showDapAlbumArt(cached)
            return
        }
        if (artKey == lastLoadedArtPath) return
        lastLoadedArtPath = artKey
        lifecycleScope.launch {
            val bitmap = app.albumArtCache.loadAlbumArt(filePath, 512, album)
            if (lastLoadedArtPath == artKey && !isDestroyed) {
                showDapAlbumArt(bitmap)
            }
        }
    }

    private fun showDapAlbumArt(bitmap: android.graphics.Bitmap?) {
        if (bitmap != null) {
            binding.ivDapAlbumArt.setImageBitmap(bitmap)
            binding.ivDapArtPlaceholder.visibility = View.GONE
            binding.ivPocketAlbumArt.setImageBitmap(bitmap)
            binding.ivPocketArtPlaceholder.visibility = View.GONE
        } else {
            binding.ivDapAlbumArt.setImageDrawable(null)
            binding.ivDapArtPlaceholder.visibility = View.VISIBLE
            binding.ivPocketAlbumArt.setImageDrawable(null)
            binding.ivPocketArtPlaceholder.visibility = View.VISIBLE
        }
    }

    private fun updateVolumeDisplay() {
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        binding.tvDapVolume.text = "VOL $cur / $max"
    }

    private fun applyImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun exitDapModeSafely() {
        if (isExitingDap) return
        isExitingDap = true

        HomeLauncherLockHelper.setHomeAliasEnabled(this, false)
        HomeLauncherLockHelper.tryStopLockTask(this)

        val pid = Process.myPid()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                app.dapRootOptimizer.restoreOnExitDapMode(pid)
            }
            finish()
        }
    }

    companion object {
        private const val TAG_DSP_DIALOG = "dap_dsp_dialog"
    }
}
