package id.rovadap.player.ui.dap

import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import id.rovadap.core.model.DapSettings
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.ActivityDapSettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DapSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDapSettingsBinding
    private val app by lazy { application as RovaDapApp }
    private var suppressListeners = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDapSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBackSettings.setOnClickListener { finish() }

        renderSettings(app.dapSettingsRepository.current(), rootAvailable = false)
        setRootSwitchesEnabled(false)
        setupListeners()

        // Non-blocking root probe on IO thread
        lifecycleScope.launch {
            val hasRoot = withContext(Dispatchers.IO) { app.dapRootOptimizer.isRootAvailable() }
            val hasPending = withContext(Dispatchers.IO) { app.dapRootOptimizer.hasPendingRestore() }
            binding.tvRootStatusBadge.text = if (hasRoot) "Root: Ready" else "Non-Root"
            setRootSwitchesEnabled(hasRoot)
            binding.btnRestoreSystem.isEnabled = hasRoot
            if (hasPending) {
                binding.btnRestoreSystem.text = "Pulihkan Pengaturan Sistem (Recovery Needed)"
            }
        }
    }

    private fun setupListeners() {
        val repo = app.dapSettingsRepository

        binding.switchDirectPcm24Bit.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(directPcm24BitOutput = checked) }
        }
        binding.switchLauncherLock.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(enableLauncherLock = checked) }
        }
        binding.switchShowOnLockScreen.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(showOnLockScreen = checked) }
        }
        binding.switchNonRootVolSkip.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(screenOffVolumeSkipNonRoot = checked) }
        }

        binding.switchRootDoze.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(rootEnableDoze = checked) }
        }
        binding.switchRootSync.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(rootPauseSync = checked) }
        }
        binding.switchRootPriority.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(rootAudioPriority = checked) }
        }
        binding.switchRootRadio.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(rootRadioSilence = checked) }
        }
        binding.switchRootVolLongPress.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(rootVolumeLongPress = checked) }
        }
        binding.switchRootLauncher.setOnCheckedChangeListener { _, checked ->
            if (!suppressListeners) repo.update { it.copy(rootLauncherOverride = checked) }
        }

        binding.btnRestoreSystem.setOnClickListener {
            lifecycleScope.launch {
                val restored = withContext(Dispatchers.IO) {
                    app.dapRootOptimizer.restoreOnExitDapMode(Process.myPid())
                }
                Toast.makeText(
                    this@DapSettingsActivity,
                    if (restored) "Pengaturan sistem dipulihkan" else "Tidak ada snapshot perubahan yang perlu dipulihkan",
                    Toast.LENGTH_SHORT
                ).show()
                binding.btnRestoreSystem.text = "Pulihkan Pengaturan Sistem (Restore Defaults)"
            }
        }
    }

    private fun renderSettings(s: DapSettings, rootAvailable: Boolean) {
        suppressListeners = true
        try {
            binding.switchDirectPcm24Bit.isChecked = s.directPcm24BitOutput
            binding.switchLauncherLock.isChecked = s.enableLauncherLock
            binding.switchShowOnLockScreen.isChecked = s.showOnLockScreen
            binding.switchNonRootVolSkip.isChecked = s.screenOffVolumeSkipNonRoot
            binding.switchRootDoze.isChecked = s.rootEnableDoze
            binding.switchRootSync.isChecked = s.rootPauseSync
            binding.switchRootPriority.isChecked = s.rootAudioPriority
            binding.switchRootRadio.isChecked = s.rootRadioSilence
            binding.switchRootVolLongPress.isChecked = s.rootVolumeLongPress
            binding.switchRootLauncher.isChecked = s.rootLauncherOverride
            setRootSwitchesEnabled(rootAvailable)
        } finally {
            suppressListeners = false
        }
    }

    private fun setRootSwitchesEnabled(enabled: Boolean) {
        binding.switchRootDoze.isEnabled = enabled
        binding.switchRootSync.isEnabled = enabled
        binding.switchRootPriority.isEnabled = enabled
        binding.switchRootRadio.isEnabled = enabled
        binding.switchRootVolLongPress.isEnabled = enabled
        binding.switchRootLauncher.isEnabled = enabled
    }
}
