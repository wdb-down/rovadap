package id.rovadap.core.model

/**
 * Configuration for Dedicated DAP Mode and optional Root Optimizer modules.
 * All Root options default to false (opt-in) so non-root devices operate safely.
 */
data class DapSettings(
    val directPcm24BitOutput: Boolean = true,
    val enableLauncherLock: Boolean = true,
    val showOnLockScreen: Boolean = true,
    val screenOffVolumeSkipNonRoot: Boolean = true,
    val rootEnableDoze: Boolean = false,
    val rootPauseSync: Boolean = false,
    val rootAudioPriority: Boolean = false,
    val rootRadioSilence: Boolean = false,
    val rootVolumeLongPress: Boolean = false,
    val rootLauncherOverride: Boolean = false
)

/**
 * Snapshot of system state captured before Root Optimizer applies changes,
 * enabling 100% deterministic rollback on DAP exit or crash recovery.
 */
data class DapRootRestoreState(
    val wasDapActive: Boolean = true,
    val previousAutoSync: String? = null,
    val previousWifiOn: String? = null,
    val previousHomeActivity: String? = null,
    val modifiedDoze: Boolean = false,
    val modifiedSync: Boolean = false,
    val modifiedPriorityPid: Int = -1,
    val modifiedWifi: Boolean = false,
    val modifiedLauncher: Boolean = false,
    val timestampMs: Long = 0L
)
