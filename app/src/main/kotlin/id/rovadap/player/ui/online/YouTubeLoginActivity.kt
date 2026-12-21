package id.rovadap.player.ui.online

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import id.rovadap.core.online.YouTubeAuthHelper
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.ActivityYoutubeLoginBinding

/**
 * Isolated WebView login screen, same pattern as Convx LoginScreen.kt.
 * WebView is destroyed as soon as login cookies are captured so RAM returns
 * to the 2 GB Redmi 4A immediately.
 *
 * Uses default hardware acceleration. Software layer on Chromium WebView 159
 * + Adreno 308 gives a blank white page.
 */
class YouTubeLoginActivity : AppCompatActivity() {

    private var binding: ActivityYoutubeLoginBinding? = null
    private var webView: WebView? = null
    private var finishedLogin = false

    private val app by lazy { application as RovaDapApp }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityYoutubeLoginBinding.inflate(layoutInflater)
        setContentView(binding!!.root)
        binding!!.btnLoginBack.setOnClickListener { finish() }
        binding!!.btnPasteCookie.setOnClickListener {
            YouTubeLoginHelper.showPasteCookieDialog(this, app) { cleanupAndFinish(notify = true) }
        }
        setupWebView()
        // Load directly in onCreate; do not wait for cookie cleanup callbacks.
        webView?.loadUrl(LOGIN_URL)
        Log.d(TAG, "onCreate loadUrl $LOGIN_URL")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val wv = WebView(this)
        webView = wv
        wv.setBackgroundColor(Color.WHITE)
        // Keep default hardware layer; do NOT force LAYER_TYPE_SOFTWARE.
        binding?.webViewContainer?.addView(
            wv,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(wv, true)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadsImagesAutomatically = true
            // Remove WebView markers so Google does not reject with disallowed_useragent.
            userAgentString = userAgentString
                .replace("; wv", "")
                .replace("Version/4.0 ", "")
        }
        Log.d(TAG, "UA ${wv.settings.userAgentString}")
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                return handleUrl(view, uri)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                val uri = url?.let { Uri.parse(it) } ?: return false
                return handleUrl(view, uri)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                Log.d(TAG, "onPageStarted $url")
                if (!finishedLogin) binding?.progressLogin?.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                Log.d(TAG, "onPageFinished $url")
                binding?.progressLogin?.visibility = View.GONE
                if (isMusicHost(url?.let { Uri.parse(it) })) checkLoginCookies()
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                if (request.isForMainFrame && isMusicHost(uri)) {
                    runOnUiThread { checkLoginCookies() }
                }
                return null
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                val desc = error?.description?.toString().orEmpty()
                Log.w(TAG, "onReceivedError ${request?.url} ${error?.errorCode} $desc")
                if (request?.isForMainFrame == true) {
                    showError("Gagal memuat halaman: $desc")
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                super.onReceivedHttpError(view, request, errorResponse)
                val code = errorResponse?.statusCode ?: 0
                Log.w(TAG, "onReceivedHttpError ${request?.url} $code")
                if (request?.isForMainFrame == true) {
                    showError("Server membalas HTTP $code. Coba Tempel Cookie manual.")
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                Log.w(TAG, "onReceivedSslError ${error?.url} ${error?.primaryError}")
                handler?.cancel()
                showError("Error SSL saat memuat halaman login.")
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                Log.w(TAG, "onRenderProcessGone didCrash=${detail?.didCrash()}")
                try {
                    (view?.parent as? ViewGroup)?.removeView(view)
                    view?.destroy()
                } catch (_: Throwable) {
                }
                webView = null
                showError("Proses WebView bermasalah. Ketuk Tempel Cookie di kanan atas.")
                return true
            }
        }
    }

    private fun handleUrl(view: WebView?, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") {
            val fallback = uri.getQueryParameter("browser_fallback_url")
                ?: runCatching {
                    Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        .getStringExtra("browser_fallback_url")
                }.getOrNull()
            Log.d(TAG, "Block non-http url: $uri fallback=$fallback")
            if (!fallback.isNullOrBlank()) {
                val fbUri = Uri.parse(fallback)
                val fbScheme = fbUri.scheme?.lowercase().orEmpty()
                val fbHost = fbUri.host?.lowercase().orEmpty()
                if ((fbScheme == "http" || fbScheme == "https") &&
                    fbHost != "play.google.com" && !fbHost.endsWith(".play.google.com")
                ) {
                    view?.loadUrl(fallback)
                }
            }
            return true
        }
        val host = uri.host?.lowercase().orEmpty()
        if (host == "play.google.com" || host.endsWith(".play.google.com")) {
            Log.d(TAG, "Block Play Store url: $uri")
            return true
        }
        return false
    }

    private fun isMusicHost(uri: Uri?): Boolean {
        if (uri == null) return false
        if (uri.scheme?.lowercase() != "https") return false
        val host = uri.host?.lowercase().orEmpty()
        return host == "music.youtube.com" || host.endsWith(".music.youtube.com")
    }

    private fun showError(message: String) {
        binding?.progressLogin?.visibility = View.GONE
        binding?.tvLoginError?.let {
            it.text = message
            it.visibility = View.VISIBLE
        }
    }

    private fun checkLoginCookies() {
        if (finishedLogin) return
        val musicCookie = CookieManager.getInstance().getCookie("https://music.youtube.com").orEmpty()
        if (!musicCookie.contains("SAPISID=") && !musicCookie.contains("__Secure-3PAPISID=")) return
        if (YouTubeAuthHelper.extractSapisid(musicCookie).isBlank()) return
        finishedLogin = true
        Log.d(TAG, "Login cookies captured")
        val saved = app.youTubeAuthStore.save(musicCookie, "Akun YouTube Music")
        if (saved) {
            app.onlineBrowseRepository.clear()
            Toast.makeText(this, "Login YouTube Music berhasil", Toast.LENGTH_SHORT).show()
        }
        cleanupAndFinish(notify = saved)
    }

    private fun cleanupAndFinish(notify: Boolean) {
        try {
            webView?.stopLoading()
            webView?.loadUrl("about:blank")
            webView?.removeAllViews()
            (webView?.parent as? ViewGroup)?.removeView(webView)
            webView?.destroy()
        } catch (_: Throwable) {
        }
        webView = null
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
        if (notify) setResult(RESULT_OK)
        finish()
    }

    override fun onDestroy() {
        val wv = webView
        if (wv != null) {
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            } catch (_: Throwable) {
            }
            webView = null
        }
        binding = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "YouTubeLogin"
        private const val LOGIN_URL =
            "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com"
    }
}
