package id.rovadap.player.ui.dsp

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import id.rovadap.core.audio.pipeline.DspEngineHolder
import id.rovadap.core.model.CrossfeedLevel
import id.rovadap.core.model.DspConfig
import id.rovadap.core.model.DspDefaults
import id.rovadap.core.model.EqFilterType
import id.rovadap.core.model.EqPreset
import id.rovadap.core.model.ReplayGainMode
import kotlinx.coroutines.flow.StateFlow

class DspViewModel(application: Application) : AndroidViewModel(application) {

    init {
        DspEngineHolder.ensureInitialized(application)
    }

    val dspConfig: StateFlow<DspConfig> = DspEngineHolder.dspConfig
    val presets: StateFlow<List<EqPreset>> = DspEngineHolder.presets

    fun setBypass(bypass: Boolean) {
        DspEngineHolder.updateConfig { it.copy(bypass = bypass) }
    }

    fun setPreampDb(db: Float) {
        DspEngineHolder.updateConfig {
            it.copy(presetName = "Custom", preampDb = db.coerceIn(-12.0f, 12.0f))
        }
    }

    fun setAutoPreamp(enabled: Boolean) {
        DspEngineHolder.updateConfig { it.copy(autoPreamp = enabled) }
    }

    fun setLimiterEnabled(enabled: Boolean) {
        DspEngineHolder.updateConfig { it.copy(limiterEnabled = enabled) }
    }

    fun setReplayGainMode(mode: ReplayGainMode) {
        DspEngineHolder.updateConfig { it.copy(replayGainMode = mode) }
    }

    fun setReplayGainFallbackDb(db: Float) {
        DspEngineHolder.updateConfig { it.copy(replayGainFallbackDb = db.coerceIn(-12.0f, 6.0f)) }
    }

    fun setStereoBalance(balance: Float) {
        DspEngineHolder.updateConfig { it.copy(stereoBalance = balance.coerceIn(-1.0f, 1.0f)) }
    }

    fun setCrossfeedLevel(level: CrossfeedLevel) {
        DspEngineHolder.updateConfig { it.copy(crossfeedLevel = level) }
    }

    fun setBandGain(index: Int, gainDb: Float) {
        DspEngineHolder.updateBand(index) { it.copy(gainDb = gainDb.coerceIn(-12.0f, 12.0f)) }
    }

    fun updateBandParams(
        index: Int,
        frequencyHz: Double,
        q: Float,
        filterType: EqFilterType,
        enabled: Boolean
    ) {
        DspEngineHolder.updateBand(index) {
            it.copy(
                frequencyHz = frequencyHz.coerceIn(20.0, 20000.0),
                q = q.coerceIn(0.3f, 10.0f),
                filterType = filterType,
                enabled = enabled
            )
        }
    }

    fun resetFlat() {
        DspEngineHolder.updateConfig {
            it.copy(
                presetName = "Flat",
                preampDb = 0.0f,
                bands = DspDefaults.defaultBands()
            )
        }
    }

    fun applyPreset(preset: EqPreset) {
        DspEngineHolder.applyPreset(preset)
    }

    fun savePreset(name: String) {
        DspEngineHolder.saveCurrentAsPreset(name)
    }

    fun deletePreset(name: String) {
        DspEngineHolder.deleteCustomPreset(name)
    }
}
