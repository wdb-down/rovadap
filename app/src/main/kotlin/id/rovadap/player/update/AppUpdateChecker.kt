package id.rovadap.player.update

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class ApkAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256Digest: String? = null
)

data class ReleaseInfo(
    val tagName: String,
    val releaseName: String,
    val body: String,
    val asset: ApkAsset
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult
    data class UpToDate(val currentVersion: String) : UpdateCheckResult
    data class Skipped(val tagName: String) : UpdateCheckResult
    data class Error(val message: String, val httpCode: Int = 0) : UpdateCheckResult
}

interface UpdatePrefsStore {
    var autoCheckEnabled: Boolean
    var lastCheckMs: Long
    var skippedTag: String
}

class SharedPreferencesUpdateStore(context: Context) : UpdatePrefsStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_CHECK_ENABLED, value).apply()
        }

    override var lastCheckMs: Long
        get() = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_CHECK_MS, value).apply()
        }

    override var skippedTag: String
        get() = prefs.getString(KEY_SKIPPED_TAG, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_SKIPPED_TAG, value).apply()
        }

    companion object {
        const val PREFS_NAME = "rovadap_update_prefs"
        const val KEY_AUTO_CHECK_ENABLED = "auto_check_enabled"
        const val KEY_LAST_CHECK_MS = "last_check_ms"
        const val KEY_SKIPPED_TAG = "skipped_tag"
    }
}

fun interface ReleaseJsonFetcher {
    /** Returns pair of (httpStatusCode, responseBody). */
    fun fetch(url: String, userAgent: String): Pair<Int, String>
}

class AppUpdateChecker(
    private val store: UpdatePrefsStore,
    private val currentVersionProvider: () -> String,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val fetcher: ReleaseJsonFetcher = defaultFetcher()
) {

    constructor(context: Context) : this(
        store = SharedPreferencesUpdateStore(context),
        currentVersionProvider = { readAppVersionName(context) }
    )

    fun isAutoCheckEnabled(): Boolean = store.autoCheckEnabled

    fun setAutoCheckEnabled(enabled: Boolean) {
        store.autoCheckEnabled = enabled
    }

    fun skipTag(tagName: String) {
        store.skippedTag = tagName.trim()
    }

    fun currentVersion(): String = currentVersionProvider()

    fun shouldAutoCheck(now: Long = nowMs()): Boolean {
        if (!store.autoCheckEnabled) return false
        val last = store.lastCheckMs
        if (last <= 0L) return true
        return (now - last) >= CHECK_INTERVAL_MS
    }

    suspend fun checkForUpdate(manual: Boolean): UpdateCheckResult? {
        val currentVersion = currentVersionProvider().ifBlank { "0.0.0" }
        val now = nowMs()
        if (!manual && !shouldAutoCheck(now)) {
            return null
        }

        val outcome = withContext(Dispatchers.IO) {
            checkBlocking(currentVersion, manual, now)
        }
        return if (!manual && outcome !is UpdateCheckResult.UpdateAvailable) {
            null
        } else {
            outcome
        }
    }

    internal fun checkBlocking(
        currentVersion: String = currentVersionProvider().ifBlank { "0.0.0" },
        manual: Boolean,
        now: Long = nowMs()
    ): UpdateCheckResult {
        if (!manual && !shouldAutoCheck(now)) {
            return UpdateCheckResult.UpToDate(currentVersion)
        }

        store.lastCheckMs = now

        val (code, body) = try {
            fetcher.fetch(LATEST_RELEASE_URL, "RovaDAP/$currentVersion")
        } catch (_: IOException) {
            return UpdateCheckResult.Error("Tidak dapat terhubung ke GitHub")
        } catch (_: Throwable) {
            return UpdateCheckResult.Error("Tidak dapat terhubung ke GitHub")
        }

        return when {
            code == 403 || code == 429 ->
                UpdateCheckResult.Error("Terlalu banyak permintaan, coba lagi nanti", code)
            code == 404 ->
                UpdateCheckResult.UpToDate(currentVersion)
            code !in 200..299 ->
                UpdateCheckResult.Error("Gagal memeriksa pembaruan (HTTP $code)", code)
            else -> evaluateReleaseBody(body, currentVersion, manual)
        }
    }

    private fun evaluateReleaseBody(
        body: String,
        currentVersion: String,
        manual: Boolean
    ): UpdateCheckResult {
        val release = parseReleaseJson(body) ?: return UpdateCheckResult.UpToDate(currentVersion)
        if (!isNewerVersion(release.tagName, currentVersion)) {
            return UpdateCheckResult.UpToDate(currentVersion)
        }
        val skipped = store.skippedTag
        if (!manual && skipped.isNotBlank() && skipped.equals(release.tagName, ignoreCase = true)) {
            return UpdateCheckResult.Skipped(release.tagName)
        }
        return UpdateCheckResult.UpdateAvailable(release)
    }

    companion object {
        const val REPO_OWNER = "wdb-down"
        const val REPO_NAME = "rovadap"
        const val LATEST_RELEASE_URL =
            "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
        const val ALLOWED_DOWNLOAD_PREFIX =
            "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/"
        const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_BODY_CHARS = 400

        fun readAppVersionName(context: Context): String {
            return try {
                val pm = context.packageManager
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(context.packageName, 0)
                }
                info.versionName?.trim().orEmpty().ifBlank { "0.0.0" }
            } catch (_: Throwable) {
                "0.0.0"
            }
        }

        fun isNewerVersion(latestTag: String, currentVersion: String): Boolean {
            val latest = parseSemverTuple(latestTag)
            val current = parseSemverTuple(currentVersion)
            for (i in 0..2) {
                if (latest[i] != current[i]) {
                    return latest[i] > current[i]
                }
            }
            return false
        }

        internal fun parseSemverTuple(raw: String): IntArray {
            val cleaned = raw.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore('-')
                .substringBefore('+')
                .trim()
            if (cleaned.isBlank()) return intArrayOf(0, 0, 0)
            val parts = cleaned.split('.')
            val out = intArrayOf(0, 0, 0)
            for (i in 0..2) {
                val token = parts.getOrNull(i).orEmpty()
                val digits = token.takeWhile { it.isDigit() }
                out[i] = digits.toIntOrNull() ?: 0
            }
            return out
        }

        fun parseReleaseJson(rawJson: String): ReleaseInfo? {
            return try {
                val obj = JSONObject(rawJson)
                if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) {
                    return null
                }
                val tagName = obj.optString("tag_name", "").trim()
                if (tagName.isBlank()) return null
                val asset = selectApkAsset(obj.optJSONArray("assets")) ?: return null
                val name = obj.optString("name", "").trim().ifBlank { tagName }
                val body = trimReleaseBody(obj.optString("body", ""))
                ReleaseInfo(
                    tagName = tagName,
                    releaseName = name,
                    body = body,
                    asset = asset
                )
            } catch (_: Throwable) {
                null
            }
        }

        fun selectApkAsset(assets: JSONArray?): ApkAsset? {
            if (assets == null || assets.length() == 0) return null
            var preferred: ApkAsset? = null
            var fallback: ApkAsset? = null
            for (i in 0 until assets.length()) {
                val item = assets.optJSONObject(i) ?: continue
                val name = item.optString("name", "").trim()
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val url = item.optString("browser_download_url", "").trim()
                if (!isAllowedDownloadUrl(url)) continue
                val size = item.optLong("size", -1L)
                val digest = item.optString("digest", "").trim().takeIf { it.isNotBlank() }
                val candidate = ApkAsset(
                    name = name,
                    downloadUrl = url,
                    sizeBytes = size,
                    sha256Digest = digest
                )
                if (name.equals("app-release.apk", ignoreCase = true)) {
                    preferred = candidate
                    break
                } else if (fallback == null) {
                    fallback = candidate
                }
            }
            return preferred ?: fallback
        }

        fun isAllowedDownloadUrl(url: String): Boolean {
            return url.startsWith(ALLOWED_DOWNLOAD_PREFIX)
        }

        internal fun trimReleaseBody(raw: String): String {
            val clean = raw.replace("\r\n", "\n").trim()
            if (clean.length <= MAX_BODY_CHARS) return clean
            return clean.take(MAX_BODY_CHARS).trimEnd() + "…"
        }

        private fun defaultFetcher(): ReleaseJsonFetcher = ReleaseJsonFetcher { url, userAgent ->
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    useCaches = false
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Connection", "close")
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                code to body
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
