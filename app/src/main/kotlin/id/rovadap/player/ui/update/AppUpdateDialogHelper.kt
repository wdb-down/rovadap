package id.rovadap.player.ui.update

import android.content.Intent
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import id.rovadap.player.R
import id.rovadap.player.update.AppUpdateChecker
import id.rovadap.player.update.AppUpdateInstaller
import id.rovadap.player.update.DownloadResult
import id.rovadap.player.update.ReleaseInfo
import id.rovadap.player.update.UpdateCheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class AppUpdateDialogHelper(
    private val activity: AppCompatActivity,
    private val installPermissionLauncher: ActivityResultLauncher<Intent>
) {

    private val checker = AppUpdateChecker(activity)
    private var pendingInstallApk: File? = null
    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    fun autoCheckIfDue() {
        if (!checker.shouldAutoCheck()) return
        checkJob?.cancel()
        checkJob = activity.lifecycleScope.launch {
            val result = checker.checkForUpdate(manual = false)
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (result is UpdateCheckResult.UpdateAvailable) {
                showUpdateAvailableDialog(result.release)
            }
        }
    }

    fun onInstallPermissionResult() {
        val apk = pendingInstallApk ?: return
        pendingInstallApk = null
        if (!apk.isFile) return
        if (AppUpdateInstaller.canRequestPackageInstalls(activity)) {
            if (!AppUpdateInstaller.launchPackageInstaller(activity, apk)) {
                Toast.makeText(activity, "Tidak dapat membuka pemasang APK", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(activity, "Izin pasang aplikasi belum diaktifkan", Toast.LENGTH_SHORT).show()
        }
    }

    fun showUpdateSettingsDialog() {
        val ctx = activity
        val pad = dp(20)
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(12), pad, dp(8))
        }

        val versionView = TextView(ctx).apply {
            text = "Versi aktif: v${checker.currentVersion()}"
            textSize = 14f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }
        container.addView(versionView)

        val switchAuto = SwitchCompat(ctx).apply {
            text = "Cek update otomatis (GitHub)"
            textSize = 14f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            isChecked = checker.isAutoCheckEnabled()
            setPadding(0, dp(14), 0, dp(6))
            setOnCheckedChangeListener { _, checked ->
                checker.setAutoCheckEnabled(checked)
            }
        }
        container.addView(switchAuto)

        val hintView = TextView(ctx).apply {
            text = "Pemeriksaan otomatis maksimal 1x per 24 jam via rilis stabil GitHub wdb-down/rovadap."
            textSize = 12f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            setPadding(0, dp(4), 0, 0)
        }
        container.addView(hintView)

        AlertDialog.Builder(ctx)
            .setTitle("Pembaruan Aplikasi")
            .setView(container)
            .setPositiveButton("Cek Pembaruan Sekarang") { _, _ ->
                runManualCheck()
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun runManualCheck() {
        val progressDialog = AlertDialog.Builder(activity)
            .setTitle("Pembaruan Aplikasi")
            .setMessage("Memeriksa rilis terbaru di GitHub…")
            .setNegativeButton("Batal") { _, _ ->
                checkJob?.cancel()
            }
            .create()
        progressDialog.show()

        checkJob?.cancel()
        checkJob = activity.lifecycleScope.launch {
            val result = checker.checkForUpdate(manual = true)
            if (progressDialog.isShowing) progressDialog.dismiss()
            if (activity.isFinishing || activity.isDestroyed) return@launch

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> showUpdateAvailableDialog(result.release)
                is UpdateCheckResult.UpToDate -> Toast.makeText(
                    activity,
                    "Sudah versi terbaru (v${result.currentVersion})",
                    Toast.LENGTH_SHORT
                ).show()
                is UpdateCheckResult.Error -> Toast.makeText(
                    activity,
                    result.message,
                    Toast.LENGTH_LONG
                ).show()
                is UpdateCheckResult.Skipped, null -> Unit
            }
        }
    }

    private fun showUpdateAvailableDialog(release: ReleaseInfo) {
        val sizeText = formatSize(release.asset.sizeBytes)
        val notes = release.body.ifBlank { "Pembaruan stabil tersedia di GitHub Releases." }
        val message = buildString {
            append("Versi baru: ${release.tagName}")
            if (sizeText.isNotBlank()) append("\nUkuran APK: $sizeText")
            append("\n\nCatatan rilis:\n$notes")
        }

        AlertDialog.Builder(activity)
            .setTitle("Pembaruan Tersedia")
            .setMessage(message)
            .setPositiveButton("Update Sekarang") { _, _ ->
                startDownloadAndInstall(release)
            }
            .setNeutralButton("Lewati Versi Ini") { _, _ ->
                checker.skipTag(release.tagName)
                Toast.makeText(activity, "Versi ${release.tagName} dilewati", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Nanti", null)
            .show()
    }

    private fun startDownloadAndInstall(release: ReleaseInfo) {
        val ctx = activity
        val pad = dp(20)
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(14), pad, dp(8))
        }
        val statusText = TextView(ctx).apply {
            text = "Mengunduh ${release.asset.name}…"
            textSize = 13f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }
        val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = release.asset.sizeBytes <= 0L
            max = 100
            progress = 0
            setPadding(0, dp(10), 0, 0)
        }
        container.addView(statusText)
        container.addView(progressBar)

        val cancelled = AtomicBoolean(false)
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Mengunduh ${release.tagName}")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Batal") { _, _ ->
                cancelled.set(true)
                downloadJob?.cancel()
            }
            .create()
        dialog.show()

        downloadJob?.cancel()
        downloadJob = activity.lifecycleScope.launch {
            val userAgent = "RovaDAP/${checker.currentVersion()}"
            val result = AppUpdateInstaller.downloadApk(
                context = ctx,
                asset = release.asset,
                userAgent = userAgent,
                cancelled = cancelled
            ) { downloaded, total ->
                val text = if (total > 0L) {
                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    "${pct}% • ${formatSize(downloaded)} / ${formatSize(total)}"
                } else {
                    formatSize(downloaded)
                }
                activity.runOnUiThread {
                    if (dialog.isShowing) {
                        statusText.text = text
                        if (total > 0L) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        }
                    }
                }
            }

            if (dialog.isShowing) dialog.dismiss()
            if (activity.isFinishing || activity.isDestroyed) return@launch

            when (result) {
                is DownloadResult.Success -> installDownloadedApk(result.apkFile)
                DownloadResult.Cancelled -> {
                    withContext(Dispatchers.IO) { AppUpdateInstaller.cleanupUpdateCache(ctx) }
                    Toast.makeText(ctx, "Unduhan dibatalkan", Toast.LENGTH_SHORT).show()
                }
                is DownloadResult.Error -> {
                    withContext(Dispatchers.IO) { AppUpdateInstaller.cleanupUpdateCache(ctx) }
                    Toast.makeText(ctx, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun installDownloadedApk(apkFile: File) {
        if (AppUpdateInstaller.canRequestPackageInstalls(activity)) {
            if (!AppUpdateInstaller.launchPackageInstaller(activity, apkFile)) {
                Toast.makeText(activity, "Tidak dapat membuka pemasang APK", Toast.LENGTH_SHORT).show()
            }
            return
        }

        pendingInstallApk = apkFile
        AlertDialog.Builder(activity)
            .setTitle("Izin Pemasangan Diperlukan")
            .setMessage("Aktifkan izin \"Pasang aplikasi dari sumber ini\" agar pembaruan RovaDAP dapat dipasang.")
            .setPositiveButton("Buka Pengaturan") { _, _ ->
                val intent = AppUpdateInstaller.createInstallPermissionIntent(activity)
                if (intent != null) {
                    installPermissionLauncher.launch(intent)
                }
            }
            .setNegativeButton("Batal") { _, _ ->
                pendingInstallApk = null
            }
            .show()
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
