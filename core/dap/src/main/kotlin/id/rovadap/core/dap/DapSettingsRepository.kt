package id.rovadap.core.dap

import android.content.Context
import android.content.SharedPreferences
import id.rovadap.core.model.DapSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persists Dedicated DAP Mode settings. All Root features default to false (opt-in).
 * Listens to SharedPreferences changes so PlaybackService and UI stay synchronized.
 */
class DapSettingsRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(loadFromPrefs())
    val settings: StateFlow<DapSettings> = _settings.asStateFlow()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _settings.value = loadFromPrefs()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
    }

    fun current(): DapSettings = loadFromPrefs()

    fun update(transform: (DapSettings) -> DapSettings) {
        val updated = transform(_settings.value)
        _settings.value = updated
        saveToPrefs(updated)
    }

    private fun loadFromPrefs(): DapSettings {
        return DapSettings(
            directPcm24BitOutput = prefs.getBoolean(KEY_DIRECT_PCM_24BIT, true),
            enableLauncherLock = prefs.getBoolean(KEY_LAUNCHER_LOCK, true),
            showOnLockScreen = prefs.getBoolean(KEY_SHOW_ON_LOCKSCREEN, true),
            screenOffVolumeSkipNonRoot = prefs.getBoolean(KEY_NONROOT_VOL_SKIP, true),
            rootEnableDoze = prefs.getBoolean(KEY_ROOT_DOZE, false),
            rootPauseSync = prefs.getBoolean(KEY_ROOT_SYNC, false),
            rootAudioPriority = prefs.getBoolean(KEY_ROOT_PRIORITY, false),
            rootRadioSilence = prefs.getBoolean(KEY_ROOT_RADIO, false),
            rootVolumeLongPress = prefs.getBoolean(KEY_ROOT_VOL_LONGPRESS, false),
            rootLauncherOverride = prefs.getBoolean(KEY_ROOT_LAUNCHER, false)
        )
    }

    private fun saveToPrefs(s: DapSettings) {
        prefs.edit()
            .putBoolean(KEY_DIRECT_PCM_24BIT, s.directPcm24BitOutput)
            .putBoolean(KEY_LAUNCHER_LOCK, s.enableLauncherLock)
            .putBoolean(KEY_SHOW_ON_LOCKSCREEN, s.showOnLockScreen)
            .putBoolean(KEY_NONROOT_VOL_SKIP, s.screenOffVolumeSkipNonRoot)
            .putBoolean(KEY_ROOT_DOZE, s.rootEnableDoze)
            .putBoolean(KEY_ROOT_SYNC, s.rootPauseSync)
            .putBoolean(KEY_ROOT_PRIORITY, s.rootAudioPriority)
            .putBoolean(KEY_ROOT_RADIO, s.rootRadioSilence)
            .putBoolean(KEY_ROOT_VOL_LONGPRESS, s.rootVolumeLongPress)
            .putBoolean(KEY_ROOT_LAUNCHER, s.rootLauncherOverride)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "rovadap_dap_settings"
        private const val KEY_DIRECT_PCM_24BIT = "direct_pcm_24bit_output"
        private const val KEY_LAUNCHER_LOCK = "enable_launcher_lock"
        private const val KEY_SHOW_ON_LOCKSCREEN = "show_on_lockscreen"
        private const val KEY_NONROOT_VOL_SKIP = "screen_off_vol_skip_nonroot"
        private const val KEY_ROOT_DOZE = "root_enable_doze"
        private const val KEY_ROOT_SYNC = "root_pause_sync"
        private const val KEY_ROOT_PRIORITY = "root_audio_priority"
        private const val KEY_ROOT_RADIO = "root_radio_silence"
        private const val KEY_ROOT_VOL_LONGPRESS = "root_vol_long_press"
        private const val KEY_ROOT_LAUNCHER = "root_launcher_override"
    }
}
