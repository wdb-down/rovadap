package id.rovadap.core.audio.pipeline

import android.content.Context
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.model.DspConfig
import id.rovadap.core.model.EqBandConfig
import id.rovadap.core.model.EqPreset
import id.rovadap.core.model.ReplayGainMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared in-process DSP engine bridge connecting PlaybackService's audio thread
 * with the UI/ViewModel layer lock-free.
 */
object DspEngineHolder {

    val floatProcessor: AudiophileFloatAudioProcessor = AudiophileFloatAudioProcessor()

    /**
     * Shared lock-free DSP kernel instance for the PC USB Audio Receiver (live stream; ReplayGain skipped).
     */
    val usbReceiverDspKernel: FloatDspKernel = FloatDspKernel(useReplayGain = false)

    @Volatile
    var isDirectPcm24BitActive: Boolean = false

    private val _pipelineStateVersion = MutableStateFlow(0L)
    val pipelineStateVersion: StateFlow<Long> = _pipelineStateVersion.asStateFlow()

    fun notifyPipelineChanged() {
        _pipelineStateVersion.value = _pipelineStateVersion.value + 1L
    }

    private var presetRepo: DspPresetRepository? = null
    private val _dspConfig = MutableStateFlow(DspConfig())
    val dspConfig: StateFlow<DspConfig> = _dspConfig.asStateFlow()

    private val _presets = MutableStateFlow<List<EqPreset>>(emptyList())
    val presets: StateFlow<List<EqPreset>> = _presets.asStateFlow()

    private var currentTrack: AudioTrackItem? = null

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (presetRepo != null) return
        val repo = DspPresetRepository(context.applicationContext)
        presetRepo = repo
        val loaded = repo.loadActiveConfig()
        _dspConfig.value = loaded
        _presets.value = repo.loadAllPresets()
        floatProcessor.updateDspConfig(loaded)
        usbReceiverDspKernel.updateDspConfig(loaded)
        applyReplayGainForCurrentTrack(loaded)
    }

    fun updateConfig(transform: (DspConfig) -> DspConfig) {
        val updated = transform(_dspConfig.value)
        _dspConfig.value = updated
        floatProcessor.updateDspConfig(updated)
        usbReceiverDspKernel.updateDspConfig(updated)
        applyReplayGainForCurrentTrack(updated)
        presetRepo?.saveActiveConfig(updated)
    }

    fun updateBand(index: Int, transform: (EqBandConfig) -> EqBandConfig) {
        updateConfig { cfg ->
            val updatedBands = cfg.bands.map { band ->
                if (band.index == index) transform(band) else band
            }
            cfg.copy(presetName = "Custom", bands = updatedBands)
        }
    }

    fun applyPreset(preset: EqPreset) {
        updateConfig { preset.config.copy(presetName = preset.name) }
    }

    fun saveCurrentAsPreset(name: String) {
        val repo = presetRepo ?: return
        val current = _dspConfig.value
        val updatedList = repo.saveCustomPreset(name, current)
        _presets.value = updatedList
        updateConfig { it.copy(presetName = name.trim().ifEmpty { "Custom EQ" }) }
    }

    fun deleteCustomPreset(name: String) {
        val repo = presetRepo ?: return
        _presets.value = repo.deleteCustomPreset(name)
    }

    fun onActiveTrackChanged(track: AudioTrackItem?) {
        currentTrack = track
        applyReplayGainForCurrentTrack(_dspConfig.value)
    }

    private fun applyReplayGainForCurrentTrack(config: DspConfig) {
        val track = currentTrack
        if (track == null || config.replayGainMode == ReplayGainMode.OFF) {
            floatProcessor.updateTrackReplayGain(null, null)
            return
        }
        val (gainDb, peak) = when (config.replayGainMode) {
            ReplayGainMode.TRACK -> track.replayGainTrackDb to track.replayGainTrackPeak
            ReplayGainMode.ALBUM -> (track.replayGainAlbumDb ?: track.replayGainTrackDb) to
                (track.replayGainAlbumPeak ?: track.replayGainTrackPeak)
            ReplayGainMode.OFF -> null to null
        }
        floatProcessor.updateTrackReplayGain(gainDb, peak)
    }
}
