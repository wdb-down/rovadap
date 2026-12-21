package id.rovadap.player.ui.online

import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.webkit.CookieManager
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import id.rovadap.player.R
import id.rovadap.player.RovaDapApp

/** Shared login / account dialogs for Online tab and DAP Mode. */
object YouTubeLoginHelper {

    fun isLoggedIn(app: RovaDapApp): Boolean = app.youTubeAuthStore.isLoggedIn()

    fun showAccountDialog(context: Context, app: RovaDapApp, onAuthChanged: () -> Unit = {}) {
        if (!isLoggedIn(app)) {
            showLoginOptionsDialog(context, app, onAuthChanged)
            return
        }
        val account = app.youTubeAuthStore.current()?.accountName.orEmpty()
        val status = if (account.isBlank()) "Login YouTube Music aktif." else "Login aktif: $account"
        AlertDialog.Builder(context)
            .setTitle("Akun YouTube Music")
            .setMessage(status)
            .setPositiveButton("Tutup", null)
            .setNegativeButton("Logout") { _, _ ->
                app.youTubeAuthStore.clear()
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                app.onlineBrowseRepository.clear()
                Toast.makeText(context, "Logout YouTube Music", Toast.LENGTH_SHORT).show()
                onAuthChanged()
            }
            .show()
    }

    fun showLoginOptionsDialog(context: Context, app: RovaDapApp, onAuthChanged: () -> Unit = {}) {
        AlertDialog.Builder(context)
            .setTitle("Login YouTube Music")
            .setItems(arrayOf("Login dengan WebView", "Tempel Cookie Manual")) { _, which ->
                if (which == 0) {
                    context.startActivity(Intent(context, YouTubeLoginActivity::class.java))
                } else {
                    showPasteCookieDialog(context, app, onAuthChanged)
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    fun showPasteCookieDialog(context: Context, app: RovaDapApp, onAuthChanged: () -> Unit = {}) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_paste_cookie, null)
        val input = view.findViewById<EditText>(R.id.etPasteCookie)
        AlertDialog.Builder(context)
            .setTitle("Tempel Cookie Manual")
            .setMessage("Tempel isi header Cookie dari music.youtube.com (harus berisi SAPISID).")
            .setView(view)
            .setPositiveButton("Simpan") { _, _ ->
                val ok = app.youTubeAuthStore.save(input.text?.toString().orEmpty())
                if (ok) {
                    app.onlineBrowseRepository.clear()
                    Toast.makeText(context, "Login tersimpan", Toast.LENGTH_SHORT).show()
                    onAuthChanged()
                } else {
                    Toast.makeText(context, "Cookie tidak berisi SAPISID", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }
}
