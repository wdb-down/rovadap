package id.rovadap.player.ui.online

import android.content.Context
import id.rovadap.core.online.YouTubeAuth
import id.rovadap.core.online.YouTubeAuthHelper

/**
 * Private SharedPreferences storage for YouTube Music login cookie.
 * No heavy encryption library; the values stay app-private (MODE_PRIVATE).
 */
class YouTubeAuthStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun current(): YouTubeAuth? {
        val cookie = prefs.getString(KEY_COOKIE, "").orEmpty()
        if (cookie.isBlank()) return null
        val sapisid = prefs.getString(KEY_SAPISID, "").orEmpty()
            .ifBlank { YouTubeAuthHelper.extractSapisid(cookie) }
        if (sapisid.isBlank()) return null
        val account = prefs.getString(KEY_ACCOUNT, "").orEmpty()
        return YouTubeAuth(cookie, sapisid, account)
    }

    fun isLoggedIn(): Boolean = current() != null

    /** Saves a raw cookie. Returns false when SAPISID / __Secure-3PAPISID is missing. */
    fun save(rawCookie: String, accountName: String = ""): Boolean {
        val cookie = YouTubeAuthHelper.normalizeCookieInput(rawCookie)
        val sapisid = YouTubeAuthHelper.extractSapisid(cookie)
        if (cookie.isBlank() || sapisid.isBlank()) return false
        prefs.edit()
            .putString(KEY_COOKIE, cookie)
            .putString(KEY_SAPISID, sapisid)
            .putString(KEY_ACCOUNT, accountName)
            .apply()
        return true
    }

    fun clear() {
        prefs.edit().remove(KEY_COOKIE).remove(KEY_SAPISID).remove(KEY_ACCOUNT).apply()
    }

    companion object {
        private const val PREFS_NAME = "rova_youtube_auth"
        private const val KEY_COOKIE = "cookie"
        private const val KEY_SAPISID = "sapisid"
        private const val KEY_ACCOUNT = "account_name"
    }
}
