package id.rovadap.core.dap

import id.rovadap.core.model.DapSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DapRootOptimizerTest {

    private class FakeShellRunner(
        private val rootAvailable: Boolean = true,
        private val initialAutoSync: String = "1",
        private val initialWifiOn: String = "1",
        private val initialLauncher: String = "Launcher: ComponentInfo{com.android.launcher3/.Launcher}"
    ) : ShellCommandRunner {
        val executedCommands = mutableListOf<String>()

        override fun isRootAvailable(): Boolean = rootAvailable

        override fun runAsRoot(command: String, timeoutMs: Long): ShellResult {
            executedCommands += command
            return when (command) {
                "settings get global auto_sync" -> ShellResult(0, initialAutoSync)
                "settings get global wifi_on" -> ShellResult(0, initialWifiOn)
                "cmd shortcut get-default-launcher" -> ShellResult(0, initialLauncher)
                else -> ShellResult(0, "")
            }
        }
    }

    @Test
    fun defaultSettings_neverRunsRootCommands() {
        val tempFile = File.createTempFile("dap_restore_noop", ".json").apply { delete() }
        val fake = FakeShellRunner()
        val optimizer = DapRootOptimizer(tempFile, fake)

        val applied = optimizer.applyOnEnterDapMode(
            settings = DapSettings(), // All root options false by default
            appPackage = "id.rovadap.player",
            pid = 1234
        )

        assertFalse(applied)
        assertTrue(fake.executedCommands.isEmpty())
        assertFalse(optimizer.hasPendingRestore())
    }

    @Test
    fun applyAndCrashRecoveryRollback_restoresExactPreviousSystemState() {
        val tempFile = File.createTempFile("dap_restore_test", ".json").apply { delete() }
        tempFile.deleteOnExit()

        val fake = FakeShellRunner(
            rootAvailable = true,
            initialAutoSync = "1",
            initialWifiOn = "1",
            initialLauncher = "Launcher: ComponentInfo{com.android.launcher3/.Launcher}"
        )
        val optimizer = DapRootOptimizer(tempFile, fake)

        val settings = DapSettings(
            rootEnableDoze = true,
            rootPauseSync = true,
            rootAudioPriority = true,
            rootRadioSilence = true,
            rootLauncherOverride = true
        )

        val applied = optimizer.applyOnEnterDapMode(
            settings = settings,
            appPackage = "id.rovadap.player",
            pid = 4321,
            dapHomeComponent = "id.rovadap.player/id.rovadap.player.ui.dap.DapHomeAlias"
        )
        assertTrue(applied)
        assertTrue(optimizer.hasPendingRestore())
        assertTrue(fake.executedCommands.contains("dumpsys deviceidle whitelist +id.rovadap.player"))
        assertTrue(fake.executedCommands.contains("dumpsys deviceidle force-idle light"))
        assertTrue(fake.executedCommands.contains("settings put global auto_sync 0"))
        assertTrue(fake.executedCommands.contains("renice -n -10 -p 4321"))
        assertTrue(fake.executedCommands.contains("svc wifi disable"))
        assertTrue(fake.executedCommands.contains("cmd package set-home-activity id.rovadap.player/id.rovadap.player.ui.dap.DapHomeAlias"))

        // Simulate crash recovery using a brand-new DapRootOptimizer instance reading snapshot JSON
        val fakeAfterRestart = FakeShellRunner(rootAvailable = true)
        val recoveryOptimizer = DapRootOptimizer(tempFile, fakeAfterRestart)
        assertTrue(recoveryOptimizer.hasPendingRestore())

        val restored = recoveryOptimizer.restoreOnExitDapMode(currentPid = 5555)
        assertTrue(restored)
        assertFalse(recoveryOptimizer.hasPendingRestore())

        assertEquals(
            listOf(
                "dumpsys deviceidle unforce",
                "settings put global auto_sync 1",
                "renice -n 0 -p 5555",
                "svc wifi enable",
                "cmd package set-home-activity com.android.launcher3/.Launcher"
            ),
            fakeAfterRestart.executedCommands
        )
    }

    @Test
    fun keepNetworkAlive_skipsWifiDisable() {
        val tempFile = File.createTempFile("dap_keepnet", ".json").apply { delete() }
        tempFile.deleteOnExit()
        val fake = FakeShellRunner(rootAvailable = true, initialWifiOn = "1")
        val optimizer = DapRootOptimizer(tempFile, fake)
        val settings = DapSettings(
            rootEnableDoze = false,
            rootPauseSync = false,
            rootAudioPriority = false,
            rootRadioSilence = true,
            rootLauncherOverride = false
        )
        val applied = optimizer.applyOnEnterDapMode(
            settings = settings,
            appPackage = "id.rovadap.player",
            pid = 1,
            keepNetworkAlive = true
        )
        // radio silence skipped, so with all others false nothing is applied
        assertFalse(applied)
        assertTrue(fake.executedCommands.none { it == "svc wifi disable" })
    }

    @Test
    fun ensureNetworkAliveForOnline_reenablesWifiIfModified() {
        val tempFile = File.createTempFile("dap_reenable_wifi", ".json").apply { delete() }
        tempFile.deleteOnExit()
        val fake = FakeShellRunner(rootAvailable = true, initialWifiOn = "1")
        val optimizer = DapRootOptimizer(tempFile, fake)
        optimizer.applyOnEnterDapMode(
            settings = DapSettings(rootRadioSilence = true),
            appPackage = "id.rovadap.player",
            pid = 1,
            keepNetworkAlive = false
        )
        assertTrue(fake.executedCommands.contains("svc wifi disable"))

        val reenabled = optimizer.ensureNetworkAliveForOnline()
        assertTrue(reenabled)
        assertTrue(fake.executedCommands.contains("svc wifi enable"))
        assertFalse(optimizer.ensureNetworkAliveForOnline())
    }
}

