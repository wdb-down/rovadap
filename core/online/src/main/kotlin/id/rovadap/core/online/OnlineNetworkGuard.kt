package id.rovadap.core.online

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

enum class NetworkStatus {
    OK,
    NO_INTERNET,
    BLOCKED,
    UNKNOWN
}

/**
 * Detects whether the app can reach the internet, including the case where
 * restricted_networking_mode=1 blocks network access for this package.
 */
object OnlineNetworkGuard {

    /**
     * Pure evaluation used by unit tests and by [check].
     */
    fun evaluate(
        hasActiveNetwork: Boolean,
        probeSucceeded: Boolean,
        probeException: Throwable? = null
    ): NetworkStatus {
        if (!hasActiveNetwork) return NetworkStatus.NO_INTERNET
        if (probeException != null) return NetworkStatus.BLOCKED
        if (!probeSucceeded) return NetworkStatus.BLOCKED
        return NetworkStatus.OK
    }

    fun hasActiveNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * Lightweight probe: try to open a connection to a known endpoint.
     * Returns true if the request completes without an IOException/SecurityException.
     */
    fun probe(): Pair<Boolean, Throwable?> {
        var conn: java.net.HttpURLConnection? = null
        return try {
            val url = java.net.URL("https://www.google.com/generate_204")
            conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.requestMethod = "HEAD"
            conn.responseCode
            true to null
        } catch (t: Throwable) {
            false to t
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }

    fun check(context: Context): NetworkStatus {
        val active = hasActiveNetwork(context)
        val (ok, ex) = probe()
        return evaluate(active, ok, ex)
    }
}