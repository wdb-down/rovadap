package id.rovadap.core.audio.pipeline

import android.content.Context
import id.rovadap.core.model.DspConfig
import id.rovadap.core.model.DspDefaults
import id.rovadap.core.model.EqPreset
import java.io.File

/**
 * Lightweight JSON persistence for active DSP settings (SharedPreferences)
 * and user-saved EQ presets stored as JSON in app filesDir.
 */
class DspPresetRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val presetsFile: File get() = File(context.filesDir, PRESETS_FILE_NAME)

    fun loadActiveConfig(): DspConfig {
        val raw = prefs.getString(KEY_ACTIVE_CONFIG, null) ?: return DspConfig()
        return DspJsonCodec.parseConfigJson(raw) ?: DspConfig()
    }

    fun saveActiveConfig(config: DspConfig) {
        prefs.edit().putString(KEY_ACTIVE_CONFIG, DspJsonCodec.serializeConfigJson(config)).apply()
    }

    fun loadAllPresets(): List<EqPreset> {
        val builtIn = DspDefaults.builtInPresets()
        val custom = loadCustomPresetsOnly()
        return builtIn + custom
    }

    fun saveCustomPreset(name: String, config: DspConfig): List<EqPreset> {
        val trimmed = name.trim().ifEmpty { "Custom EQ" }
        val existingCustom = loadCustomPresetsOnly().toMutableList()
        val savedConfig = config.copy(presetName = trimmed)
        val idx = existingCustom.indexOfFirst { it.name.equals(trimmed, ignoreCase = true) }
        val preset = EqPreset(name = trimmed, isBuiltIn = false, config = savedConfig)
        if (idx >= 0) {
            existingCustom[idx] = preset
        } else {
            existingCustom.add(preset)
        }
        writeCustomPresetsFile(existingCustom)
        return DspDefaults.builtInPresets() + existingCustom
    }

    fun deleteCustomPreset(name: String): List<EqPreset> {
        val updated = loadCustomPresetsOnly().filterNot { it.name.equals(name, ignoreCase = true) }
        writeCustomPresetsFile(updated)
        return DspDefaults.builtInPresets() + updated
    }

    private fun loadCustomPresetsOnly(): List<EqPreset> {
        val file = presetsFile
        if (!file.isFile) return emptyList()
        return try {
            DspJsonCodec.parsePresetListJson(file.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeCustomPresetsFile(presets: List<EqPreset>) {
        try {
            presetsFile.writeText(DspJsonCodec.serializePresetListJson(presets), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val PREFS_NAME = "rovadap_dsp_prefs"
        private const val KEY_ACTIVE_CONFIG = "active_dsp_config"
        private const val PRESETS_FILE_NAME = "eq_presets.json"
    }
}
