package id.rovadap.player.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class AppUpdateCheckerTest {

    private class FakeUpdateStore(
        override var autoCheckEnabled: Boolean = true,
        override var lastCheckMs: Long = 0L,
        override var skippedTag: String = ""
    ) : UpdatePrefsStore

    @Test
    fun isNewerVersion_handlesPrefixSuffixAndSemverTuples() {
        assertTrue(AppUpdateChecker.isNewerVersion("v1.0.1", "1.0.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("V1.1.0", "v1.0.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("v2.0.0", "1.9.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.2.1", "1.2"))

        assertFalse(AppUpdateChecker.isNewerVersion("v1.2.0", "1.2"))
        assertFalse(AppUpdateChecker.isNewerVersion("v1.0.0", "1.0.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("v1.0.0", "1.0.0-beta"))
        assertFalse(AppUpdateChecker.isNewerVersion("v1.0.0-rc1", "1.0.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("v0.9.9", "1.0.0"))
    }

    @Test
    fun parseReleaseJson_ignoresDraftAndPrerelease() {
        val validAssets = JSONArray().put(
            JSONObject()
                .put("name", "app-release.apk")
                .put("size", 4951191L)
                .put("browser_download_url", "https://github.com/wdb-down/rovadap/releases/download/v1.1.0/app-release.apk")
        )
        val draftJson = JSONObject()
            .put("tag_name", "v1.1.0")
            .put("draft", true)
            .put("prerelease", false)
            .put("assets", validAssets)
            .toString()
        val preJson = JSONObject()
            .put("tag_name", "v1.1.0-beta")
            .put("draft", false)
            .put("prerelease", true)
            .put("assets", validAssets)
            .toString()
        val stableJson = JSONObject()
            .put("tag_name", "v1.1.0")
            .put("draft", false)
            .put("prerelease", false)
            .put("body", "Fix & improvements")
            .put("assets", validAssets)
            .toString()

        assertNull(AppUpdateChecker.parseReleaseJson(draftJson))
        assertNull(AppUpdateChecker.parseReleaseJson(preJson))
        val parsed = AppUpdateChecker.parseReleaseJson(stableJson)
        assertNotNull(parsed)
        assertEquals("v1.1.0", parsed?.tagName)
        assertEquals("app-release.apk", parsed?.asset?.name)
    }

    @Test
    fun selectApkAsset_prioritizesAppReleaseAndValidatesGithubPrefix() {
        val badUrl = JSONObject()
            .put("name", "app-release.apk")
            .put("size", 100L)
            .put("browser_download_url", "https://evil.example.com/app-release.apk")
        val otherApk = JSONObject()
            .put("name", "rovadap-universal.apk")
            .put("size", 5000000L)
            .put("browser_download_url", "https://github.com/wdb-down/rovadap/releases/download/v1.1.0/rovadap-universal.apk")
        val preferredApk = JSONObject()
            .put("name", "app-release.apk")
            .put("size", 4951191L)
            .put("digest", "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
            .put("browser_download_url", "https://github.com/wdb-down/rovadap/releases/download/v1.1.0/app-release.apk")

        assertNull(AppUpdateChecker.selectApkAsset(JSONArray().put(badUrl)))

        val picked = AppUpdateChecker.selectApkAsset(JSONArray().put(otherApk).put(preferredApk))
        assertEquals("app-release.apk", picked?.name)
        assertEquals(4951191L, picked?.sizeBytes)
        assertNotNull(AppUpdateInstaller.extractSha256Hex(picked?.sha256Digest))
    }

    @Test
    fun throttle24Hours_toggleAndSkippedTagBehavior() {
        val store = FakeUpdateStore(autoCheckEnabled = true, lastCheckMs = 1_000_000L, skippedTag = "v1.1.0")
        val calls = AtomicInteger(0)
        var now = 1_000_000L + 60_000L // +1 minute (< 24h)
        val stableJson = JSONObject()
            .put("tag_name", "v1.1.0")
            .put("draft", false)
            .put("prerelease", false)
            .put(
                "assets",
                JSONArray().put(
                    JSONObject()
                        .put("name", "app-release.apk")
                        .put("size", 4951191L)
                        .put("browser_download_url", "https://github.com/wdb-down/rovadap/releases/download/v1.1.0/app-release.apk")
                )
            ).toString()

        val checker = AppUpdateChecker(
            store = store,
            currentVersionProvider = { "1.0.0" },
            nowMs = { now },
            fetcher = { _, _ ->
                calls.incrementAndGet()
                200 to stableJson
            }
        )

        // Auto-check throttled within 24h.
        assertFalse(checker.shouldAutoCheck(now))
        checker.checkBlocking(manual = false, now = now)
        assertEquals(0, calls.get())

        // After 24h, auto-check runs, sees skipped_tag == v1.1.0 -> returns Skipped.
        now += AppUpdateChecker.CHECK_INTERVAL_MS
        assertTrue(checker.shouldAutoCheck(now))
        val skippedRes = checker.checkBlocking(manual = false, now = now)
        assertTrue(skippedRes is UpdateCheckResult.Skipped)
        assertEquals(1, calls.get())

        // Manual check works even if auto-check is OFF and ignores skipped_tag.
        checker.setAutoCheckEnabled(false)
        assertFalse(checker.shouldAutoCheck(now + AppUpdateChecker.CHECK_INTERVAL_MS))
        val manualRes = checker.checkBlocking(manual = true, now = now)
        assertTrue(manualRes is UpdateCheckResult.UpdateAvailable)
        assertEquals(2, calls.get())
    }

    @Test
    fun rateLimitAndNetworkErrors_mapToClearMessages() {
        val store = FakeUpdateStore()
        val rateLimited = AppUpdateChecker(
            store = store,
            currentVersionProvider = { "1.0.0" },
            fetcher = { _, _ -> 429 to "{}" }
        )
        val errRate = rateLimited.checkBlocking(manual = true)
        assertTrue(errRate is UpdateCheckResult.Error)
        assertEquals("Terlalu banyak permintaan, coba lagi nanti", (errRate as UpdateCheckResult.Error).message)

        val offline = AppUpdateChecker(
            store = store,
            currentVersionProvider = { "1.0.0" },
            fetcher = { _, _ -> throw IOException("timeout") }
        )
        val errNet = offline.checkBlocking(manual = true)
        assertTrue(errNet is UpdateCheckResult.Error)
        assertEquals("Tidak dapat terhubung ke GitHub", (errNet as UpdateCheckResult.Error).message)
    }
}
