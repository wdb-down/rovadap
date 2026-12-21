package id.rovadap.player.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

sealed interface DownloadResult {
    data class Success(val apkFile: File) : DownloadResult
    data object Cancelled : DownloadResult
    data class Error(val message: String) : DownloadResult
}

object AppUpdateInstaller {

    private const val UPDATES_DIR = "updates"
    private const val MAX_REDIRECTS = 5
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val BUFFER_BYTES = 8 * 1024

    fun updatesDir(context: Context): File =
        File(context.applicationContext.cacheDir, UPDATES_DIR)

    fun cleanupUpdateCache(context: Context) {
        try {
            val dir = updatesDir(context)
            if (!dir.exists()) return
            dir.listFiles()?.forEach { file ->
                if (file.isFile) file.delete()
            }
        } catch (_: Throwable) {
        }
    }

    suspend fun downloadApk(
        context: Context,
        asset: ApkAsset,
        userAgent: String,
        cancelled: AtomicBoolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): DownloadResult = withContext(Dispatchers.IO) {
        if (!AppUpdateChecker.isAllowedDownloadUrl(asset.downloadUrl)) {
            return@withContext DownloadResult.Error("URL unduhan tidak valid")
        }

        val dir = updatesDir(context)
        if (!dir.exists()) dir.mkdirs()

        val safeName = sanitizeApkFileName(asset.name)
        val finalFile = File(dir, safeName)
        val partFile = File(dir, "$safeName.part")
        cleanupStaleFiles(dir, keepName = null)

        var conn: HttpURLConnection? = null
        try {
            conn = openFollowingHttpsRedirects(asset.downloadUrl, userAgent)
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext DownloadResult.Error("Gagal mengunduh APK (HTTP $code)")
            }

            val totalBytes = when {
                conn.contentLengthLong > 0L -> conn.contentLengthLong
                asset.sizeBytes > 0L -> asset.sizeBytes
                else -> -1L
            }

            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(BUFFER_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (cancelled.get()) {
                            partFile.delete()
                            cleanupUpdateCache(context)
                            return@withContext DownloadResult.Cancelled
                        }
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        onProgress(downloaded, totalBytes)
                    }
                    output.flush()
                }
            }

            if (cancelled.get()) {
                partFile.delete()
                cleanupUpdateCache(context)
                return@withContext DownloadResult.Cancelled
            }

            if (!partFile.isFile || partFile.length() <= 0L) {
                partFile.delete()
                return@withContext DownloadResult.Error("File unduhan kosong")
            }
            if (asset.sizeBytes > 0L && partFile.length() != asset.sizeBytes) {
                partFile.delete()
                return@withContext DownloadResult.Error("Ukuran file APK tidak sesuai")
            }
            val expectedSha = extractSha256Hex(asset.sha256Digest)
            if (expectedSha != null) {
                val actualSha = computeSha256Hex(partFile)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    partFile.delete()
                    return@withContext DownloadResult.Error("Verifikasi SHA-256 APK gagal")
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            DownloadResult.Success(finalFile)
        } catch (_: kotlinx.coroutines.CancellationException) {
            partFile.delete()
            cleanupUpdateCache(context)
            DownloadResult.Cancelled
        } catch (t: Throwable) {
            partFile.delete()
            cleanupUpdateCache(context)
            DownloadResult.Error(t.message?.takeIf { it.isNotBlank() } ?: "Gagal mengunduh APK")
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun createInstallPermissionIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )
    }

    fun launchPackageInstaller(context: Context, apkFile: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    internal fun extractSha256Hex(digest: String?): String? {
        val raw = digest?.trim().orEmpty()
        if (!raw.startsWith("sha256:", ignoreCase = true)) return null
        val hex = raw.substringAfter(':').trim()
        return if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            hex
        } else {
            null
        }
    }

    private fun computeSha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val bytes = md.digest()
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    private fun sanitizeApkFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
        val clean = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return when {
            clean.isBlank() -> "rovadap-update.apk"
            clean.endsWith(".apk", ignoreCase = true) -> clean
            else -> "$clean.apk"
        }
    }

    private fun cleanupStaleFiles(dir: File, keepName: String?) {
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name != keepName) f.delete()
        }
    }

    private fun openFollowingHttpsRedirects(initialUrl: String, userAgent: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!currentUrl.startsWith("https://", ignoreCase = true)) {
                throw SecurityException("Unduhan harus menggunakan HTTPS")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                if (location.isBlank()) throw IllegalStateException("Redirect kosong")
                currentUrl = URL(URL(currentUrl), location).toString()
                continue
            }
            return conn
        }
        throw IllegalStateException("Terlalu banyak pengalihan URL")
    }
}
