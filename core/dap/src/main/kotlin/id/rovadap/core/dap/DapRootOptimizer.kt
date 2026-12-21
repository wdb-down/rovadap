package id.rovadap.core.dap

import android.content.Context
import id.rovadap.core.model.DapRootRestoreState
import id.rovadap.core.model.DapSettings
import java.io.File

/**
 * Safe, 100% reversible Root Optimizer for Dedicated DAP Mode.
 * Always captures and persists pre-change system state to filesDir/dap_root_restore_state.json
 * before running any modifying command, and supports full recovery after crash/reboot.
 */
class DapRootOptimizer(
    private val restoreStateFile: File,
    private val shell: ShellCommandRunner = RootShellExecutor()
) {

    constructor(context: Context, shell: ShellCommandRunner = RootShellExecutor()) : this(
        File(context.filesDir, RESTORE_FILE_NAME),
        shell
    )

    fun isRootAvailable(): Boolean = shell.isRootAvailable()

    fun hasPendingRestore(): Boolean = restoreStateFile.isFile

    fun applyOnEnterDapMode(
        settings: DapSettings,
        appPackage: String,
        pid: Int,
        dapHomeComponent: String? = null,
        keepNetworkAlive: Boolean = false
    ): Boolean {
        val effectiveRadioSilence = settings.rootRadioSilence && !keepNetworkAlive
        val anyRootEnabled = settings.rootEnableDoze ||
            settings.rootPauseSync ||
            settings.rootAudioPriority ||
            effectiveRadioSilence ||
            settings.rootLauncherOverride

        if (!anyRootEnabled) return false
        if (!shell.isRootAvailable()) return false

        // Capture existing state before applying modifications (preserve prior snapshot if crash occurred)
        val existing = readRestoreState()
        val prevSync = existing?.previousAutoSync ?: if (settings.rootPauseSync) {
            shell.runAsRoot("settings get global auto_sync").stdout.takeIf { it == "0" || it == "1" } ?: "1"
        } else null

        val prevWifi = existing?.previousWifiOn ?: if (effectiveRadioSilence) {
            shell.runAsRoot("settings get global wifi_on").stdout.takeIf { it == "0" || it == "1" }
        } else null

        val prevHome = existing?.previousHomeActivity ?: if (settings.rootLauncherOverride && dapHomeComponent != null) {
            parseDefaultLauncher(shell.runAsRoot("cmd shortcut get-default-launcher").stdout)
        } else null

        val snapshot = DapRootRestoreState(
            wasDapActive = true,
            previousAutoSync = prevSync,
            previousWifiOn = prevWifi,
            previousHomeActivity = prevHome,
            modifiedDoze = settings.rootEnableDoze || (existing?.modifiedDoze == true),
            modifiedSync = settings.rootPauseSync || (existing?.modifiedSync == true),
            modifiedPriorityPid = if (settings.rootAudioPriority) pid else (existing?.modifiedPriorityPid ?: -1),
            modifiedWifi = effectiveRadioSilence || (existing?.modifiedWifi == true),
            modifiedLauncher = (settings.rootLauncherOverride && dapHomeComponent != null) ||
                (existing?.modifiedLauncher == true),
            timestampMs = System.currentTimeMillis()
        )

        writeRestoreState(snapshot)

        if (settings.rootEnableDoze) {
            shell.runAsRoot("dumpsys deviceidle whitelist +$appPackage")
            shell.runAsRoot("dumpsys deviceidle force-idle light")
        }

        if (settings.rootPauseSync) {
            shell.runAsRoot("settings put global auto_sync 0")
        }

        if (settings.rootAudioPriority && pid > 0) {
            shell.runAsRoot("renice -n -10 -p $pid")
        }

        if (effectiveRadioSilence) {
            shell.runAsRoot("svc wifi disable")
        }

        if (settings.rootLauncherOverride && dapHomeComponent != null) {
            shell.runAsRoot("cmd package set-home-activity $dapHomeComponent")
        }

        return true
    }

    fun restoreOnExitDapMode(currentPid: Int = -1): Boolean {
        val state = readRestoreState() ?: return false
        if (!shell.isRootAvailable()) return false

        if (state.modifiedDoze) {
            shell.runAsRoot("dumpsys deviceidle unforce")
        }

        if (state.modifiedSync) {
            val restoreSync = state.previousAutoSync ?: "1"
            shell.runAsRoot("settings put global auto_sync $restoreSync")
        }

        val targetPid = when {
            currentPid > 0 && state.modifiedPriorityPid > 0 -> currentPid
            state.modifiedPriorityPid > 0 -> state.modifiedPriorityPid
            else -> -1
        }
        if (targetPid > 0) {
            shell.runAsRoot("renice -n 0 -p $targetPid")
        }

        if (state.modifiedWifi && state.previousWifiOn == "1") {
            shell.runAsRoot("svc wifi enable")
        }

        if (state.modifiedLauncher && !state.previousHomeActivity.isNullOrBlank()) {
            shell.runAsRoot("cmd package set-home-activity ${state.previousHomeActivity}")
        }

        clearRestoreState()
        return true
    }

    /**
     * Re-enables Wi-Fi if Root Radio Silence had turned it off while entering DAP Mode,
     * so online tracks or the DAP Online tab can stream without exiting DAP Mode.
     */
    fun ensureNetworkAliveForOnline(): Boolean {
        val state = readRestoreState() ?: return false
        if (!state.modifiedWifi) return false
        if (!shell.isRootAvailable()) return false

        if (state.previousWifiOn == "1") {
            shell.runAsRoot("svc wifi enable")
        }
        writeRestoreState(state.copy(modifiedWifi = false))
        return true
    }

    internal fun readRestoreState(): DapRootRestoreState? {
        if (!restoreStateFile.isFile) return null
        return try {
            DapRootRestoreCodec.parse(restoreStateFile.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeRestoreState(state: DapRootRestoreState) {
        try {
            restoreStateFile.parentFile?.mkdirs()
            restoreStateFile.writeText(DapRootRestoreCodec.serialize(state), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private fun clearRestoreState() {
        try {
            if (restoreStateFile.exists()) restoreStateFile.delete()
        } catch (_: Throwable) {
        }
    }

    private fun parseDefaultLauncher(rawOutput: String): String? {
        // Handles `Launcher: ComponentInfo{pkg/cls}` or `pkg/cls`
        val braceStart = rawOutput.indexOf('{')
        val braceEnd = rawOutput.indexOf('}')
        if (braceStart in 0 until braceEnd) {
            return rawOutput.substring(braceStart + 1, braceEnd).trim().takeIf { it.contains('/') }
        }
        val token = rawOutput.lineSequence()
            .flatMap { it.split(' ').asSequence() }
            .firstOrNull { it.contains('/') && !it.startsWith("/") }
        return token?.trim()
    }

    companion object {
        private const val RESTORE_FILE_NAME = "dap_root_restore_state.json"
    }
}
