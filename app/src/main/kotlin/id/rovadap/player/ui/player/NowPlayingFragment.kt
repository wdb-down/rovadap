package id.rovadap.player.ui.player

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import id.rovadap.core.audio.controller.SleepTimerController
import id.rovadap.core.audio.pipeline.DspEngineHolder
import id.rovadap.core.model.PlaybackUiState
import id.rovadap.core.model.RepeatMode
import id.rovadap.player.R
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.FragmentNowPlayingBinding
import id.rovadap.player.ui.MainActivity
import id.rovadap.player.ui.TimeFormatter
import id.rovadap.player.ui.dap.DapModeActivity
import id.rovadap.player.ui.dap.DapSettingsActivity
import id.rovadap.player.ui.playlist.PlaylistDialogHelper
import id.rovadap.player.ui.usb.UsbReceiverActivity
import kotlinx.coroutines.launch

class NowPlayingFragment : Fragment() {

    private var _binding: FragmentNowPlayingBinding? = null
    private val binding get() = _binding!!

    private val viewModel: NowPlayingViewModel by viewModels()
    private val app by lazy { requireActivity().application as RovaDapApp }
    private var isUserSeeking = false

    private var lastTrackKey: String? = null
    private var lastTechKey: String? = null
    private var lastPlayingState: Boolean? = null
    private var lastShuffleState: Boolean? = null
    private var lastRepeatMode: RepeatMode? = null
    private var lastDurationSec: Long = -1L
    private var lastElapsedSec: Long = -1L
    private var lastQueueSize: Int = -1

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentNowPlayingBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.btnPlayPause.setOnClickListener { viewModel.togglePlayPause() }
        binding.btnNext.setOnClickListener { viewModel.skipNext() }
        binding.btnPrev.setOnClickListener { viewModel.skipPrevious() }
        binding.btnShuffle.setOnClickListener { viewModel.toggleShuffle() }
        binding.btnRepeat.setOnClickListener { viewModel.cycleRepeatMode() }

        binding.btnOpenDsp.setOnClickListener { (activity as? MainActivity)?.openDspTab() }
        binding.btnQuickBypass.setOnClickListener {
            DspEngineHolder.updateConfig { it.copy(bypass = !it.bypass) }
        }
        binding.btnSleepTimer.setOnClickListener {
            SleepTimerDialogHelper.show(requireContext())
        }
        binding.btnAddToPlaylist.setOnClickListener {
            val current = viewModel.playbackState.value.currentTrack
            if (current == null) {
                Toast.makeText(requireContext(), "No active track selected", Toast.LENGTH_SHORT).show()
            } else {
                PlaylistDialogHelper.showAddTracksToPlaylistDialog(
                    requireContext(),
                    app.playlistRepository,
                    listOf(current)
                )
            }
        }
        binding.btnActivateDap.setOnClickListener {
            startActivity(Intent(requireContext(), DapModeActivity::class.java))
        }
        binding.btnDapSettings.setOnClickListener {
            startActivity(Intent(requireContext(), DapSettingsActivity::class.java))
        }
        binding.btnUsbDacReceiver.setOnClickListener {
            startActivity(Intent(requireContext(), UsbReceiverActivity::class.java))
        }
        binding.btnOpenQueue.setOnClickListener {
            QueueBottomSheetDialog(requireContext(), app, viewLifecycleOwner.lifecycleScope).show()
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvElapsed.text = TimeFormatter.formatMs(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                seekBar?.progress?.let { viewModel.seekTo(it.toLong()) }
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.playbackState.collect { renderPlayback(it) }
                }
                launch {
                    SleepTimerController.state.collect { timerState ->
                        binding.btnSleepTimer.text = if (timerState.isActive) {
                            "⏱ ${TimeFormatter.formatMs(timerState.remainingMs)}"
                        } else {
                            "Timer"
                        }
                    }
                }
                launch {
                    viewModel.albumArt.collect { bitmap ->
                        if (bitmap != null) {
                            binding.ivAlbumArt.setImageBitmap(bitmap)
                            binding.ivArtPlaceholder.visibility = View.GONE
                        } else {
                            binding.ivAlbumArt.setImageDrawable(null)
                            binding.ivArtPlaceholder.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }
    }

    private fun renderPlayback(state: PlaybackUiState) {
        val track = state.currentTrack
        val trackKey = track?.let { "${it.id}|${it.title}|${it.artist}|${it.album}|${it.filePath}|${it.artworkUri}" }
        if (trackKey != lastTrackKey) {
            lastTrackKey = trackKey
            if (track == null) {
                binding.tvPlayerTitle.text = getString(R.string.no_track_selected)
                binding.tvPlayerArtistAlbum.text = ""
            } else {
                binding.tvPlayerTitle.text = track.title
                binding.tvPlayerArtistAlbum.text = "${track.artist} — ${track.album}"
            }
            viewModel.loadAlbumArtIfNeeded(track?.filePath, track?.album, track?.artworkUri)
        }

        val tech = state.technicalInfo
        val techKey = "${tech.sourceLabel}|${tech.format}|${tech.sampleRateHz}|${tech.bitDepth}|${tech.bitrateKbps}|${tech.outputPath}|${tech.outputDeviceName}|${tech.outputCapabilitiesSummary}|${tech.is32BitFloatPipelineActive}|${tech.pipelineOutputMode}|${tech.isDspBypassed}|${tech.isGaplessReady}"
        if (techKey != lastTechKey) {
            lastTechKey = techKey
            binding.tvTechFormat.text = if (tech.sourceLabel != "LOCAL") "${tech.format} (${tech.sourceLabel})" else tech.format
            binding.tvTechSampleRate.text = tech.formattedSampleRate()
            binding.tvTechBitDepth.text = tech.formattedBitDepth()
            binding.tvTechBitrate.text = tech.formattedBitrate()
            val capSuffix = tech.outputCapabilitiesSummary?.let { " ($it)" }.orEmpty()
            binding.tvTechOutputPath.text = "${tech.formattedOutputLabel()}$capSuffix"

            binding.tvBadgeFloat.visibility = if (tech.is32BitFloatPipelineActive) View.VISIBLE else View.GONE
            if (tech.is32BitFloatPipelineActive) {
                binding.tvBadgeFloat.text = if (tech.isDspBypassed) {
                    "BYPASS • ${tech.pipelineOutputMode.label}"
                } else {
                    "DSP ACTIVE • ${tech.pipelineOutputMode.label}"
                }
            }
            binding.btnQuickBypass.text = if (tech.isDspBypassed) "Bypass: ON" else "Bypass: OFF"
            binding.tvBadgeGapless.visibility = if (tech.isGaplessReady) View.VISIBLE else View.GONE
        }

        if (state.isPlaying != lastPlayingState) {
            lastPlayingState = state.isPlaying
            binding.btnPlayPause.setImageResource(
                if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
        }

        if (state.isShuffleEnabled != lastShuffleState) {
            lastShuffleState = state.isShuffleEnabled
            binding.btnShuffle.text = if (state.isShuffleEnabled) "Shuffle" else "Seq"
            binding.btnShuffle.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (state.isShuffleEnabled) R.color.accent_gold else R.color.text_secondary
                )
            )
        }

        if (state.repeatMode != lastRepeatMode) {
            lastRepeatMode = state.repeatMode
            binding.btnRepeat.text = when (state.repeatMode) {
                RepeatMode.OFF -> "Rpt Off"
                RepeatMode.ALL -> "Rpt All"
                RepeatMode.ONE -> "Rpt 1"
            }
            binding.btnRepeat.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (state.repeatMode == RepeatMode.OFF) R.color.text_secondary else R.color.signal_green
                )
            )
        }

        if (state.queue.size != lastQueueSize) {
            lastQueueSize = state.queue.size
            binding.btnOpenQueue.text = "Antrean (${state.queue.size})"
        }

        val duration = state.durationMs.coerceAtLeast(0L)
        val maxSeek = duration.toInt().coerceAtLeast(1)
        if (binding.seekBar.max != maxSeek) {
            binding.seekBar.max = maxSeek
        }
        if (!isUserSeeking) {
            binding.seekBar.progress = state.positionMs.toInt().coerceIn(0, maxSeek)
            val elapsedSec = state.positionMs / 1000L
            if (elapsedSec != lastElapsedSec) {
                lastElapsedSec = elapsedSec
                binding.tvElapsed.text = TimeFormatter.formatMs(state.positionMs)
            }
        }
        val durationSec = duration / 1000L
        if (durationSec != lastDurationSec) {
            lastDurationSec = durationSec
            binding.tvDuration.text = TimeFormatter.formatMs(duration)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        lastTrackKey = null
        lastTechKey = null
        lastPlayingState = null
        lastShuffleState = null
        lastRepeatMode = null
        lastDurationSec = -1L
        lastElapsedSec = -1L
        lastQueueSize = -1
        _binding = null
    }
}
