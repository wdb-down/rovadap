package id.rovadap.core.online

import java.security.MessageDigest

/** Stored YouTube Music login data (raw cookie + extracted SAPISID). */
data class YouTubeAuth(
    val cookie: String,
    val sapisid: String,
    val accountName: String = ""
) {
    val isLoggedIn: Boolean get() = cookie.isNotBlank() && sapisid.isNotBlank()
}

/**
 * Builds standard YouTube Web auth headers (SAPISIDHASH). Used ONLY for
 * WEB_REMIX browse/search/next calls. Never used for /youtubei/v1/player.
 */
object YouTubeAuthHelper {

    const val ORIGIN = "https://music.youtube.com"

    fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    /**
     * Standard SAPISIDHASH: SHA-1 input uses SPACES
     * (`"<unix> <sapisid> <origin>"`), while the header value uses an underscore
     * between timestamp and hash: `"<unix>_<sha1>"`.
     */
    fun sapisidHash(
        sapisid: String,
        unixSec: Long = System.currentTimeMillis() / 1000L,
        origin: String = ORIGIN
    ): String {
        val hashInput = "$unixSec $sapisid $origin"
        return "${unixSec}_${sha1Hex(hashInput)}"
    }

    /** Extracts SAPISID (or __Secure-3PAPISID fallback) from a raw cookie string. */
    fun extractSapisid(cookie: String): String {
        val pairs = cookie.split(";").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
        }
        pairs.firstOrNull { it.first == "SAPISID" && it.second.isNotBlank() }?.let { return it.second }
        pairs.firstOrNull { it.first == "__Secure-3PAPISID" && it.second.isNotBlank() }?.let { return it.second }
        return ""
    }

    /**
     * Cleans pasted cookie text: trims whitespace/newlines and removes a leading
     * `Cookie:` label some browsers include when copying.
     */
    fun normalizeCookieInput(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("Cookie:", ignoreCase = true)) {
            text = text.substringAfter(':').trim()
        }
        return text.replace(Regex("\\s*\\r?\\n\\s*"), " ").trim()
    }

    /** Auth headers for WEB_REMIX requests only. */
    fun buildAuthHeaders(
        cookie: String,
        sapisid: String,
        unixSec: Long = System.currentTimeMillis() / 1000L,
        origin: String = ORIGIN
    ): Map<String, String> {
        val referer = if (origin.endsWith("/")) origin else "$origin/"
        return linkedMapOf(
            "Authorization" to "SAPISIDHASH ${sapisidHash(sapisid, unixSec, origin)}",
            "Cookie" to cookie,
            "Origin" to origin,
            "Referer" to referer,
            "X-Origin" to origin,
            "X-Goog-AuthUser" to "0",
            "X-Goog-Api-Format-Version" to "1"
        )
    }
}

/**
 * Process-wide auth source wired by RovaDapApp from private SharedPreferences.
 */
object YouTubeAuthSession {
    @Volatile
    var provider: (() -> YouTubeAuth?)? = null

    fun current(): YouTubeAuth? = provider?.invoke()?.takeIf { it.isLoggedIn }
}
