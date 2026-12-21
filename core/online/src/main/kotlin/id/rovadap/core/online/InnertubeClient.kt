package id.rovadap.core.online

import id.rovadap.core.audio.online.ONLINE_USER_AGENT
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * Lightweight guest-mode InnerTube (YouTube Music) client.
 * No login, no third-party libraries. Uses HttpURLConnection + org.json.
 */
class InnertubeClient(
    private val apiKey: String = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30",
    private val hl: String = "en",
    private val gl: String = "US",
    private val authProvider: (() -> YouTubeAuth?)? = { YouTubeAuthSession.current() }
) {

    data class ClientProfile(
        val key: String,
        val clientName: String,
        val clientVersion: String,
        val clientId: String,
        val userAgent: String,
        val osName: String? = null,
        val osVersion: String? = null,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val androidSdkVersion: Int? = null,
        val embedUrl: String? = null
    )

    private data class PlayerAttempt(val stream: ResolvedStream?, val status: String)

    private data class WebPostResult(
        val json: JSONObject?,
        val code: Int,
        val timedOut: Boolean = false,
        val ioError: Boolean = false
    )

    @Volatile
    private var visitorData: String? = null

    /** Strict validation: visitorData must be 10..80 chars and URL-safe only. */
    fun isValidVisitorData(value: String?): Boolean = InnertubeClient.isValidVisitorData(value)

    /** Clean JSON-based visitor data fetch; never scrape full HTML. Cached in memory. */
    fun ensureVisitorData(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) {
            val cached = visitorData
            if (isValidVisitorData(cached)) return cached
            visitorData = null
        } else {
            visitorData = null
        }
        return try {
            val fetched = fetchVisitorDataFromEndpoint()
            if (isValidVisitorData(fetched)) {
                visitorData = fetched
                logDebug("fetched visitorData len=${fetched!!.length}")
                fetched
            } else {
                if (fetched != null) logDebug("visitorData invalid len=${fetched.length}")
                null
            }
        } catch (t: Throwable) {
            logDebug("ensureVisitorData error=${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun fetchVisitorDataFromEndpoint(): String? {
        val url = "https://youtubei.googleapis.com/youtubei/v1/visitor_id?alt=json&key=$apiKey"
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", WEB_REMIX_PROFILE.userAgent)
            val body = JSONObject().apply { put("context", contextFor(WEB_REMIX_PROFILE)) }
            conn.outputStream.use { os -> os.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = try { conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300) } catch (_: Throwable) { null }
                logDebug("visitor_id HTTP $code body=${err ?: ""}")
                return null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(text).optJSONObject("responseContext")?.optString("visitorData", "")?.takeIf { it.isNotBlank() }
        } finally {
            try { conn.disconnect() } catch (_: Throwable) { }
        }
    }

    /** Extracts `visitorData` from YouTube Music HTML. Exposed for tests. */
    fun parseVisitorDataFromHtml(html: String): String? {
        if (html.isBlank()) return null
        val match = VISITOR_DATA_REGEX.find(html) ?: return null
        return match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    /**
     * Search songs. Returns list of OnlineTrack.
     * [filterParam] optional InnerTube search filter params string.
     */
    fun search(query: String, filterParam: String = ""): List<OnlineTrack> {
        if (query.isBlank()) return emptyList()
        val body = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("query", query)
            if (filterParam.isNotBlank()) put("params", filterParam)
        }
        val url = "https://music.youtube.com/youtubei/v1/search?alt=json&key=$apiKey"
        val response = postWithRetry(url, body, WEB_REMIX_PROFILE, extraHeaders = webAuthHeaders()) ?: return emptyList()
        val rcVd = response.optJSONObject("responseContext")?.optString("visitorData", "")
        if (isValidVisitorData(rcVd)) {
            if (visitorData.isNullOrBlank() || !isValidVisitorData(visitorData)) {
                visitorData = rcVd
            }
        }
        return parseSearch(response)
    }

    /** Filtered WEB_REMIX search for Albums / Artists; returns navigable shelf items. */
    fun searchShelfItems(query: String, filterParam: String = ""): List<OnlineShelfItem> {
        if (query.isBlank()) return emptyList()
        val body = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("query", query)
            if (filterParam.isNotBlank()) put("params", filterParam)
        }
        val url = "https://music.youtube.com/youtubei/v1/search?alt=json&prettyPrint=false&key=$apiKey"
        val response = postWithRetry(url, body, WEB_REMIX_PROFILE, extraHeaders = webAuthHeaders()) ?: return emptyList()
        val rcVd = response.optJSONObject("responseContext")?.optString("visitorData", "")
        if (isValidVisitorData(rcVd) && (visitorData.isNullOrBlank() || !isValidVisitorData(visitorData))) {
            visitorData = rcVd
        }
        return try {
            OnlineBrowseParser.parseSearchShelfItems(response)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Exposed for unit tests. */
    fun parseSearchShelfItemsJson(json: String): List<OnlineShelfItem> {
        return try {
            OnlineBrowseParser.parseSearchShelfItems(JSONObject(json))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Resolve a direct audio stream URL for [videoId].
     * Ensures visitorData is present (required on IPv4), then tries guest-mode clients
     * proven in Convx (`IOS 21.03.1` -> `ANDROID_VR 1.65.10` -> `IPADOS 21.03.3` -> `IOS 20.10.4` -> ...).
     * Skips any client keys listed in [excludedClients] (used for HTTP 403 fallback).
     */
    fun resolveStream(videoId: String, excludedClients: Set<String> = emptySet()): ResolvedStream? {
        if (videoId.isBlank()) return null
        ensureVisitorData()
        val first = resolveGuestPass(videoId, excludedClients)
        if (first.first != null) return first.first
        var ageGate = first.second
        // If all clients failed (e.g. stale visitorData), refresh visitorData once and retry.
        if (ensureVisitorData(forceRefresh = true) != null) {
            val second = resolveGuestPass(videoId, excludedClients)
            if (second.first != null) return second.first
            ageGate = ageGate || second.second
        }
        // Age-gate only: one logged-in fallback attempt, and only when the user is logged in.
        if (ageGate) {
            val auth = authProvider?.invoke()?.takeIf { it.isLoggedIn }
            if (auth != null) {
                val stream = tryResolveAgeGateAuth(videoId, auth)
                if (stream != null) return stream
            }
        }
        return null
    }

    /** Guest pass: normal clients, then the embedded client only after an age-gate status. */
    private fun resolveGuestPass(videoId: String, excludedClients: Set<String>): Pair<ResolvedStream?, Boolean> {
        var ageGate = false
        for (profile in STREAM_CLIENTS) {
            if (profile.key in excludedClients) continue
            val attempt = tryResolveWithClient(videoId, profile)
            attempt.stream?.let { return it to true }
            if (isAgeGateStatus(attempt.status)) ageGate = true
        }
        if (ageGate) {
            val embedded = EMBEDDED_PROFILE
            if (embedded.key !in excludedClients) {
                safeLogD("resolve videoId=$videoId age-gate fallback guest embedded client=${embedded.key}")
                val attempt = tryResolveWithClient(videoId, embedded)
                attempt.stream?.let { return it to true }
            }
        }
        return null to ageGate
    }

    /** Auth fallback used ONLY for age-gated tracks when a valid login session exists. */
    private fun tryResolveAgeGateAuth(videoId: String, auth: YouTubeAuth): ResolvedStream? {
        val profile = AGE_GATE_AUTH_PROFILE
        val body = buildPlayerRequestBody(videoId, profile)
        val url = playerEndpoint(profile, videoId)
        val headers = buildClientHeaders(profile) + ageGateAuthHeaders(auth)
        safeLogD("resolve videoId=$videoId age-gate auth fallback client=${profile.key}")
        val response = post(url, body, profile, extraHeaders = headers) ?: return null
        val attempt = parsePlayer(response, videoId, profile)
        return attempt.stream
    }

    private fun ageGateAuthHeaders(auth: YouTubeAuth): Map<String, String> =
        YouTubeAuthHelper.buildAuthHeaders(auth.cookie, auth.sapisid, origin = ORIGIN_YOUTUBE)

    /** Exposed for tests: headers of the age-gate auth fallback (includes SAPISIDHASH + Cookie). */
    fun buildAgeGateAuthHeadersForTest(auth: YouTubeAuth): Map<String, String> =
        buildClientHeaders(AGE_GATE_AUTH_PROFILE) + ageGateAuthHeaders(auth)

    /** Exposed for tests: client key of the age-gate auth fallback. */
    fun ageGateAuthClientKey(): String = AGE_GATE_AUTH_PROFILE.key

    /** Exposed for tests: embedded guest fallback profile. */
    fun embeddedProfileForTest(): ClientProfile = EMBEDDED_PROFILE

    /** Exposed for tests: true when a playability status means age/login gating. */
    fun isAgeGateStatusForTest(status: String): Boolean = isAgeGateStatus(status)

    /** Builds the InnerTube `/player` JSON request body for [profile]. Exposed for tests. */
    fun buildPlayerRequestBody(videoId: String, profile: ClientProfile): JSONObject {
        return JSONObject().apply {
            put("context", contextFor(profile))
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
    }

    /** Auth headers only for WEB_REMIX browse/search/next when logged in. */
    private fun webAuthHeaders(): Map<String, String>? {
        val auth = authProvider?.invoke() ?: return null
        if (!auth.isLoggedIn) return null
        return YouTubeAuthHelper.buildAuthHeaders(auth.cookie, auth.sapisid)
    }

    /** Exposed for tests: headers for WEB_REMIX requests (may include SAPISIDHASH). */
    fun buildWebHeadersForTest(profile: ClientProfile): Map<String, String> {
        val auth = webAuthHeaders()
        val headers = linkedMapOf<String, String>()
        headers.putAll(buildClientHeaders(profile, includeVisitorData = auth == null))
        auth?.let { headers.putAll(it) }
        return headers
    }

    /** Exposed for tests: player request headers must NEVER include Cookie/Authorization. */
    fun buildPlayerHeadersForTest(profile: ClientProfile): Map<String, String> =
        buildClientHeaders(profile)

    /** Builds HTTP headers required by InnerTube and stream CDN for [profile]. Exposed for tests. */
    fun buildClientHeaders(profile: ClientProfile, includeVisitorData: Boolean = true): Map<String, String> {
        val origin = if (profile.key == "WEB_REMIX") ORIGIN_YOUTUBE_MUSIC else ORIGIN_YOUTUBE
        val headers = linkedMapOf(
            "User-Agent" to profile.userAgent,
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Connection" to "keep-alive",
            "X-Goog-Api-Format-Version" to "1",
            "X-YouTube-Client-Name" to profile.clientId,
            "X-YouTube-Client-Version" to profile.clientVersion,
            "Origin" to origin,
            "X-Origin" to origin,
            "Referer" to "$origin/"
        )
        if (includeVisitorData) {
            visitorData?.takeIf { isValidVisitorData(it) }?.let { headers["X-Goog-Visitor-Id"] = it }
        }
        return headers
    }

    /** Host selection per client profile. Exposed for tests. */
    fun hostForClient(profile: ClientProfile): String = InnertubeClient.hostForClient(profile)

    /** Full player endpoint URL for a client profile. Exposed for tests. */
    fun playerEndpoint(profile: ClientProfile, videoId: String): String =
        "${hostForClient(profile)}/youtubei/v1/player?alt=json&prettyPrint=false&key=$apiKey"

    private fun tryResolveWithClient(videoId: String, profile: ClientProfile): PlayerAttempt {
        val body = buildPlayerRequestBody(videoId, profile)
        val host = hostForClient(profile)
        val url = "$host/youtubei/v1/player?alt=json&prettyPrint=false&key=$apiKey"
        val response = post(url, body, profile) ?: return PlayerAttempt(null, "HTTP_ERROR")
        return parsePlayer(response, videoId, profile)
    }

    /** Public entry for tests. */
    fun parsePlayerJson(json: String, videoId: String): ResolvedStream? {
        return try {
            parsePlayer(JSONObject(json), videoId, DEFAULT_FALLBACK_PROFILE).stream
        } catch (_: Throwable) {
            null
        }
    }

    private fun parsePlayer(json: JSONObject, videoId: String, profile: ClientProfile): PlayerAttempt {
        val playabilityObj = json.optJSONObject("playabilityStatus")
        val playability = playabilityObj?.optString("status", "").orEmpty()
        val reason = playabilityObj?.optString("reason", "").orEmpty()
        safeLogD("player videoId=$videoId client=${profile.key} status=$playability reason=$reason")
        if (playability != "OK") {
            return PlayerAttempt(null, playability)
        }
        val streaming = json.optJSONObject("streamingData") ?: return PlayerAttempt(null, playability)
        val formats = mutableListOf<JSONObject>()
        streaming.optJSONArray("adaptiveFormats")?.let { arr ->
            for (i in 0 until arr.length()) formats.add(arr.getJSONObject(i))
        }
        val audioCandidates = formats.filter { f ->
            val mime = f.optString("mimeType", "")
            mime.startsWith("audio/") && f.optString("url").isNotBlank()
        }
        if (audioCandidates.isEmpty()) {
            safeLogD("resolve videoId=$videoId client=${profile.key} no direct audio URLs (adaptiveFormats=${formats.size})")
            return PlayerAttempt(null, playability)
        }

        val candidateMaps = audioCandidates.map { f ->
            val clen = f.optString("contentLength", "").toLongOrNull() ?: f.optLong("contentLength", -1L)
            mapOf(
                "itag" to f.optInt("itag", 0),
                "mimeType" to f.optString("mimeType", ""),
                "bitrate" to f.optInt("bitrate", 0),
                "url" to f.optString("url", ""),
                "contentLength" to clen
            )
        }
        val best = OnlineStreamResolver.selectBest(candidateMaps) ?: return PlayerAttempt(null, playability)
        val url = best["url"] as? String ?: return PlayerAttempt(null, playability)
        val itag = best["itag"] as? Int ?: 0
        val mime = best["mimeType"] as? String ?: ""
        val bitrate = (best["bitrate"] as? Int ?: 0) / 1000
        val contentLength = (best["contentLength"] as? Long)?.takeIf { it > 0L } ?: -1L
        val expiresSec = streaming.optLong("expiresInSeconds", 0L)
        val ttlMs = if (expiresSec > 60L) (expiresSec - 60L) * 1000L else 4 * 60 * 60 * 1000L
        val expiresAt = OnlineStreamResolver.expiryFromNow(ttlMs = ttlMs)
        safeLogD("resolved videoId=$videoId client=${profile.key} itag=$itag clen=$contentLength mime=${mime.substringBefore(";").trim()}")
        return PlayerAttempt(
            ResolvedStream(
                url = url,
                mimeType = mime.substringBefore(";").trim(),
                bitrateKbps = if (bitrate > 0) bitrate else when (itag) { 251 -> 160; 140 -> 128; else -> 128 },
                itag = itag,
                expiresAtMs = expiresAt,
                userAgent = profile.userAgent,
                clientKey = profile.key,
                contentLength = contentLength
            ),
            playability
        )
    }

    // ---------------------------------------------------------- Browse / Radio (WEB_REMIX only)

    /**
     * POSTs to a music.youtube.com WEB_REMIX endpoint. Keeps the proven /player
     * client profiles completely untouched (Fase 5A stays intact).
     */
    private fun postWebRemix(
        path: String,
        body: JSONObject,
        guestFallbackOnAuthError: Boolean = false
    ): WebPostResult {
        val url = "https://music.youtube.com/youtubei/v1/$path?alt=json&prettyPrint=false&key=$apiKey"
        val authHeaders = webAuthHeaders()
        val usedAuth = authHeaders != null
        // When using Cookie + Authorization, do not mix in stale guest visitorData.
        val requestBody = if (usedAuth) stripVisitorData(body) else body
        val headers = linkedMapOf<String, String>()
        headers.putAll(buildClientHeaders(WEB_REMIX_PROFILE, includeVisitorData = !usedAuth))
        if (usedAuth) headers.putAll(authHeaders!!)
        var result = postWebRemixWithRetry(url, requestBody, headers)
        if (result.json == null && usedAuth && guestFallbackOnAuthError &&
            (result.code == 401 || result.code == 403)
        ) {
            safeLogD("postWebRemix $path auth HTTP ${result.code}; retry as guest")
            result = postWebRemixWithRetry(url, body, buildClientHeaders(WEB_REMIX_PROFILE))
        }
        result.json?.let { response ->
            val rcVd = response.optJSONObject("responseContext")?.optString("visitorData", "")
            if (isValidVisitorData(rcVd) && (visitorData.isNullOrBlank() || !isValidVisitorData(visitorData))) {
                visitorData = rcVd
            }
        }
        return result
    }

    /** Retries up to 3 attempts in total, only for timeout / IO errors. */
    private fun postWebRemixWithRetry(
        url: String,
        body: JSONObject,
        headers: Map<String, String>
    ): WebPostResult {
        var last = WebPostResult(null, 0, ioError = true)
        for (attempt in 0 until WEB_REMIX_MAX_ATTEMPTS) {
            last = postWebRemixOnce(url, body, headers)
            if (last.json != null) return last
            if (!last.timedOut && !last.ioError) return last
            if (attempt < WEB_REMIX_MAX_ATTEMPTS - 1) {
                try { Thread.sleep(WEB_REMIX_RETRY_DELAY_MS) } catch (_: InterruptedException) { }
            }
        }
        return last
    }

    private fun postWebRemixOnce(
        url: String,
        body: JSONObject,
        headers: Map<String, String>
    ): WebPostResult {
        var conn: HttpURLConnection? = null
        var code = 0
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = WEB_REMIX_CONNECT_TIMEOUT_MS
            conn.readTimeout = WEB_REMIX_READ_TIMEOUT_MS
            conn.doOutput = true
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            conn.setRequestProperty("Content-Type", "application/json")
            // Avoid stale keep-alive / HTTP2 pool sockets hanging on mobile networks.
            conn.setRequestProperty("Connection", "close")
            val payload = body.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { os -> os.write(payload) }
            code = conn.responseCode
            if (code !in 200..299) {
                val err = try {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(200)
                } catch (_: Throwable) { null }
                logDebug("POST $url client=${WEB_REMIX_PROFILE.key} HTTP $code body=${err ?: ""}")
                return WebPostResult(null, code)
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            WebPostResult(JSONObject(text), code)
        } catch (t: SocketTimeoutException) {
            logDebug("POST $url client=${WEB_REMIX_PROFILE.key} error=${t.javaClass.simpleName}: ${t.message}")
            WebPostResult(null, code, timedOut = true)
        } catch (t: IOException) {
            logDebug("POST $url client=${WEB_REMIX_PROFILE.key} error=${t.javaClass.simpleName}: ${t.message}")
            WebPostResult(null, code, ioError = true)
        } catch (t: Throwable) {
            logDebug("POST $url client=${WEB_REMIX_PROFILE.key} error=${t.javaClass.simpleName}: ${t.message}")
            WebPostResult(null, code)
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }

    private fun errorFor(result: WebPostResult): OnlineBrowseError = when {
        result.timedOut -> OnlineBrowseError.NETWORK_TIMEOUT
        result.code == 401 || result.code == 403 -> OnlineBrowseError.AUTH_REJECTED
        result.ioError -> OnlineBrowseError.NETWORK
        else -> OnlineBrowseError.UNKNOWN
    }

    private fun stripVisitorData(body: JSONObject): JSONObject = try {
        val copy = JSONObject(body.toString())
        copy.optJSONObject("context")?.optJSONObject("client")?.remove("visitorData")
        copy
    } catch (_: Throwable) {
        body
    }

    /** Home / Discover shelves (`browseId = FEmusic_home`). Max 6 shelves x 12 items. */
    fun fetchHomeShelves(continuation: String? = null): OnlineHomeResult {
        val body = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("browseId", "FEmusic_home")
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
        }
        val result = postWebRemix("browse", body, guestFallbackOnAuthError = true)
        val response = result.json ?: return OnlineHomeResult(emptyList(), null, errorFor(result))
        return try {
            OnlineBrowseParser.parseHome(response)
        } catch (_: Throwable) {
            OnlineHomeResult(emptyList(), null, OnlineBrowseError.UNKNOWN)
        }
    }

    /** Generic WEB_REMIX browse returning shelves (Home, New releases, Charts, Explore). */
    private fun fetchBrowseShelves(browseId: String): OnlineHomeResult {
        val body = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("browseId", browseId)
        }
        val result = postWebRemix("browse", body, guestFallbackOnAuthError = true)
        val response = result.json ?: return OnlineHomeResult(emptyList(), null, errorFor(result))
        return try {
            OnlineBrowseParser.parseHome(response)
        } catch (_: Throwable) {
            OnlineHomeResult(emptyList(), null, OnlineBrowseError.UNKNOWN)
        }
    }

    /**
     * New releases tab (`FEmusic_new_releases`). When empty, falls back to the
     * new-releases shelf from `FEmusic_explore` so the tab is never blank.
     */
    fun fetchNewReleases(): OnlineHomeResult {
        val direct = fetchBrowseShelves("FEmusic_new_releases")
        if (direct.shelves.isNotEmpty()) return direct
        val explore = fetchBrowseShelves("FEmusic_explore")
        return pickNewReleases(explore)
    }

    /** Charts tab (`FEmusic_charts`). */
    fun fetchCharts(): OnlineHomeResult = fetchBrowseShelves("FEmusic_charts")

    /**
     * Account playlists (`FEmusic_liked_playlists`) using WEB_REMIX auth headers.
     * Returns a single shelf of playlists (Liked Music + user playlists).
     */
    fun fetchLikedPlaylists(): OnlineHomeResult {
        val body = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("browseId", "FEmusic_liked_playlists")
        }
        val result = postWebRemix("browse", body)
        val response = result.json ?: return OnlineHomeResult(emptyList(), null, errorFor(result))
        return try {
            val items = OnlineBrowseParser.parseLikedPlaylists(response)
            if (items.isEmpty()) OnlineHomeResult(emptyList(), null, OnlineBrowseError.EMPTY_LIBRARY)
            else OnlineHomeResult(listOf(OnlineHomeShelf("Pustaka", items)), null)
        } catch (_: Throwable) {
            OnlineHomeResult(emptyList(), null, OnlineBrowseError.UNKNOWN)
        }
    }

    /** Exposed for unit tests. */
    fun parseLikedPlaylistsJson(json: String): List<OnlineShelfItem> {
        return try {
            OnlineBrowseParser.parseLikedPlaylists(JSONObject(json))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Picks new-release shelves from an Explore result. Exposed for tests. */
    fun pickNewReleases(explore: OnlineHomeResult): OnlineHomeResult {
        val matched = explore.shelves.filter { shelf ->
            val t = shelf.title.lowercase()
            t.contains("new release") || t.contains("rilis baru") ||
                t.contains("new album") || t.contains("baru") || t.contains("latest")
        }
        return when {
            matched.isNotEmpty() -> OnlineHomeResult(matched, null)
            explore.shelves.isNotEmpty() -> explore
            else -> OnlineHomeResult(emptyList(), null)
        }
    }

    /** Album / playlist detail (`MPREb_...`, `OLAK5uy_...`, `VL...`). */
    fun fetchAlbumDetail(browseId: String): OnlineAlbumDetail? {
        if (browseId.isBlank()) return null
        val body = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("browseId", browseId)
        }
        val response = postWebRemix("browse", body).json ?: return null
        return try {
            OnlineBrowseParser.parseAlbum(response, browseId)
        } catch (_: Throwable) {
            null
        }
    }

    /** Artist detail (`UC...`) with Top Songs and Albums/Singles. */
    fun fetchArtistDetail(browseId: String): OnlineArtistDetail? {
        if (browseId.isBlank()) return null
        val body = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("browseId", browseId)
        }
        val response = postWebRemix("browse", body).json ?: return null
        return try {
            OnlineBrowseParser.parseArtist(response, browseId)
        } catch (_: Throwable) {
            null
        }
    }

    /** Radio / automix related tracks for a seed video (`next` with `RDAMVM<id>`). */
    fun fetchRadioTracks(
        seedVideoId: String,
        existingVideoIds: Set<String> = emptySet(),
        limit: Int = OnlineRadioRepository.DEFAULT_LIMIT
    ): List<OnlineTrack> {
        if (seedVideoId.isBlank()) return emptyList()
        val playlistId = "RDAMVM$seedVideoId"
        val body = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("videoId", seedVideoId)
            put("playlistId", playlistId)
            put("isAudioOnly", true)
        }
        val response = postWebRemix("next", body).json
        val tracks = if (response != null) {
            try {
                OnlineBrowseParser.parseRadio(response, seedVideoId, existingVideoIds, limit)
            } catch (_: Throwable) {
                emptyList()
            }
        } else emptyList()
        logDebug("radio videoId=$seedVideoId tracks=${tracks.size}")
        if (tracks.isNotEmpty()) return tracks

        // Fallback: let YouTube Music build the watch-next queue from the video alone.
        val fallbackBody = JSONObject().apply {
            put("context", contextFor(WEB_REMIX_PROFILE))
            put("videoId", seedVideoId)
            put("isAudioOnly", true)
        }
        val fallback = postWebRemix("next", fallbackBody).json ?: return emptyList()
        return try {
            OnlineBrowseParser.parseRadio(fallback, seedVideoId, existingVideoIds, limit)
                .also { logDebug("radio fallback videoId=$seedVideoId tracks=${it.size}") }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Exposed for unit tests. */
    fun parseHomeJson(json: String): OnlineHomeResult {
        return try {
            OnlineBrowseParser.parseHome(JSONObject(json))
        } catch (_: Throwable) {
            OnlineHomeResult(emptyList(), null)
        }
    }

    /** Exposed for unit tests. */
    fun parseAlbumJson(json: String, browseId: String): OnlineAlbumDetail? {
        return try {
            OnlineBrowseParser.parseAlbum(JSONObject(json), browseId)
        } catch (_: Throwable) {
            null
        }
    }

    /** Exposed for unit tests. */
    fun parseArtistJson(json: String, browseId: String): OnlineArtistDetail? {
        return try {
            OnlineBrowseParser.parseArtist(JSONObject(json), browseId)
        } catch (_: Throwable) {
            null
        }
    }

    /** Exposed for unit tests. */
    fun parseRadioJson(
        json: String,
        seedVideoId: String,
        existingVideoIds: Set<String> = emptySet(),
        limit: Int = OnlineRadioRepository.DEFAULT_LIMIT
    ): List<OnlineTrack> {
        return try {
            OnlineBrowseParser.parseRadio(JSONObject(json), seedVideoId, existingVideoIds, limit)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun parseSearchJson(json: String): List<OnlineTrack> {
        return try { parseSearch(JSONObject(json)) } catch (_: Throwable) { emptyList() }
    }

    private fun parseSearch(json: JSONObject): List<OnlineTrack> {
        val structured = try {
            OnlineBrowseParser.parseSearchTracks(json)
        } catch (_: Throwable) {
            emptyList()
        }
        if (structured.isNotEmpty()) return structured
        val results = mutableListOf<OnlineTrack>()
        collectTracks(json, results)
        return results
    }

    private fun collectTracks(node: Any?, out: MutableList<OnlineTrack>) {
        when (node) {
            is JSONObject -> {
                if (node.has("musicResponsiveListItemRenderer")) {
                    val item = node.getJSONObject("musicResponsiveListItemRenderer")
                    extractTrack(item)?.let { t ->
                        if (out.none { it.videoId == t.videoId }) out.add(t)
                    }
                }
                extractTrack(node)?.let { t ->
                    if (out.none { it.videoId == t.videoId }) out.add(t)
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    try { collectTracks(node.get(k), out) } catch (_: Throwable) { }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    try { collectTracks(node.get(i), out) } catch (_: Throwable) { }
                }
            }
        }
    }

    private fun extractTrack(obj: JSONObject): OnlineTrack? {
        val videoId = findVideoId(obj) ?: return null
        val title = findTitle(obj)
        val artist = findArtist(obj)
        val thumbnail = findThumbnail(obj)
        val duration = findDuration(obj)
        if (title.isBlank()) return null
        return OnlineTrack(
            videoId = videoId,
            title = title,
            artist = artist.ifBlank { "Unknown Artist" },
            album = "",
            durationMs = duration,
            thumbnailUrl = thumbnail
        )
    }

    private fun findVideoId(obj: JSONObject): String? {
        fun search(o: JSONObject): String? {
            if (o.has("watchEndpoint")) {
                val we = o.optJSONObject("watchEndpoint")
                val vid = we?.optString("videoId", "")
                if (!vid.isNullOrBlank()) return vid
            }
            if (o.has("videoId")) {
                val v = o.optString("videoId", "")
                if (v.isNotBlank()) return v
            }
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                try {
                    val v = o.get(k)
                    if (v is JSONObject) {
                        val r = search(v)
                        if (r != null) return r
                    } else if (v is JSONArray) {
                        for (i in 0 until v.length()) {
                            val el = v.opt(i)
                            if (el is JSONObject) {
                                val r = search(el)
                                if (r != null) return r
                            }
                        }
                    }
                } catch (_: Throwable) { }
            }
            return null
        }
        return search(obj)
    }

    private fun findTitle(obj: JSONObject): String {
        val flex = obj.optJSONArray("flexColumns")
        if (flex != null && flex.length() > 0) {
            val first = flex.optJSONObject(0)
            val text = first?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")
            val runs = text?.optJSONArray("runs")
            if (runs != null && runs.length() > 0) {
                return runs.optJSONObject(0)?.optString("text", "") ?: ""
            }
            val simple = text?.optString("text", "")
            if (!simple.isNullOrBlank()) return simple
        }
        val titleObj = obj.optJSONObject("title")
        val runs = titleObj?.optJSONArray("runs")
        if (runs != null && runs.length() > 0) return runs.optJSONObject(0)?.optString("text", "") ?: ""
        return titleObj?.optString("text", "") ?: ""
    }

    private fun findArtist(obj: JSONObject): String {
        val flex = obj.optJSONArray("flexColumns")
        if (flex != null && flex.length() > 1) {
            val second = flex.optJSONObject(1)
            val text = second?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")
            val runs = text?.optJSONArray("runs")
            if (runs != null && runs.length() > 0) {
                val sb = StringBuilder()
                for (i in 0 until runs.length()) {
                    val t = runs.optJSONObject(i)?.optString("text", "") ?: ""
                    if (t.isNotBlank()) {
                        if (sb.isNotEmpty()) sb.append(" ")
                        sb.append(t)
                    }
                }
                if (sb.isNotEmpty()) return sb.toString()
            }
        }
        return ""
    }

    private fun findThumbnail(obj: JSONObject): String {
        fun search(o: JSONObject): String? {
            if (o.has("thumbnail")) {
                val th = o.optJSONObject("thumbnail")
                val musicTh = th?.optJSONObject("musicThumbnailRenderer")
                val thumbs = musicTh?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                    ?: th?.optJSONArray("thumbnails")
                if (thumbs != null && thumbs.length() > 0) {
                    var best = ""
                    var bestW = 0
                    for (i in 0 until thumbs.length()) {
                        val t = thumbs.optJSONObject(i)
                        val url = t?.optString("url", "") ?: ""
                        val w = t?.optInt("width", 0) ?: 0
                        if (url.isNotBlank() && w >= bestW) { best = url; bestW = w }
                    }
                    if (best.isNotBlank()) return best
                }
            }
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                try {
                    val v = o.get(k)
                    if (v is JSONObject) {
                        val r = search(v)
                        if (r != null) return r
                    } else if (v is JSONArray) {
                        for (i in 0 until v.length()) {
                            val el = v.opt(i)
                            if (el is JSONObject) {
                                val r = search(el)
                                if (r != null) return r
                            }
                        }
                    }
                } catch (_: Throwable) { }
            }
            return null
        }
        return search(obj) ?: ""
    }

    private fun findDuration(obj: JSONObject): Long {
        fun parseText(s: String): Long {
            val parts = s.trim().split(":")
            if (parts.size < 2) return 0L
            return try {
                var total = 0L
                for (p in parts) {
                    total = total * 60 + p.trim().toLong()
                }
                total * 1000L
            } catch (_: Throwable) { 0L }
        }
        var found = ""
        fun walk(o: Any?) {
            when (o) {
                is JSONObject -> {
                    if (o.has("text")) {
                        val t = o.optString("text", "")
                        if (t.matches(Regex("\\d+:\\d{2}(:\\d{2})?"))) {
                            if (found.isEmpty()) found = t
                        }
                    }
                    val keys = o.keys()
                    while (keys.hasNext()) walk(o.opt(keys.next()))
                }
                is JSONArray -> for (i in 0 until o.length()) walk(o.opt(i))
            }
        }
        walk(obj)
        return if (found.isNotEmpty()) parseText(found) else 0L
    }

    private fun contextFor(profile: ClientProfile): JSONObject {
        val c = JSONObject().apply {
            put("clientName", profile.clientName)
            put("clientVersion", profile.clientVersion)
            put("hl", hl)
            put("gl", gl)
            profile.osName?.let { put("osName", it) }
            profile.osVersion?.let { put("osVersion", it) }
            profile.deviceMake?.let { put("deviceMake", it) }
            profile.deviceModel?.let { put("deviceModel", it) }
            profile.androidSdkVersion?.let { put("androidSdkVersion", it) }
            visitorData?.takeIf { isValidVisitorData(it) }?.let { put("visitorData", it) }
        }
        return JSONObject().apply {
            put("client", c)
            profile.embedUrl?.let { embed ->
                put("thirdParty", JSONObject().put("embedUrl", embed))
            }
        }
    }

    private fun open(
        url: String,
        method: String,
        profile: ClientProfile,
        extraHeaders: Map<String, String>? = null
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        for ((k, v) in buildClientHeaders(profile)) {
            conn.setRequestProperty(k, v)
        }
        extraHeaders?.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    /**
     * Guest-only POST. The /player resolve path always calls this with no
     * extraHeaders so Cookie/Authorization can never reach stream resolution.
     */
    private fun post(
        url: String,
        body: JSONObject,
        profile: ClientProfile,
        extraHeaders: Map<String, String>? = null
    ): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(url, "POST", profile, extraHeaders)
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { os ->
                os.write(body.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = try { conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300) } catch (_: Throwable) { null }
                logDebug("POST $url client=${profile.key} HTTP $code body=${err ?: ""}")
                return null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(text)
        } catch (t: Throwable) {
            logDebug("POST $url client=${profile.key} error=${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }

    /** One retry for transient timeouts on WEB_REMIX browse/search (mobile data can drop a request). */
    private fun postWithRetry(
        url: String,
        body: JSONObject,
        profile: ClientProfile,
        attempts: Int = 2,
        extraHeaders: Map<String, String>? = null
    ): JSONObject? {
        var result: JSONObject? = null
        for (i in 0 until attempts) {
            result = post(url, body, profile, extraHeaders)
            if (result != null) break
        }
        return result
    }

    private fun logDebug(msg: String) = safeLogD(msg)

    private fun safeLogD(msg: String) {
        try {
            android.util.Log.d("InnertubeClient", msg)
        } catch (_: Throwable) {
            // Safe no-op under JVM unit tests where android.util.Log is unmocked.
        }
    }

    private fun isAgeGateStatus(status: String): Boolean =
        status == "LOGIN_REQUIRED" || status == "AGE_CHECK_REQUIRED" || status == "CONTENT_CHECK_REQUIRED"

    companion object {
        /** Strict validation for visitorData. Exposed for tests. */
        fun isValidVisitorData(value: String?): Boolean {
            if (value.isNullOrBlank()) return false
            if (value.length !in 10..80) return false
            return value.matches(Regex("[A-Za-z0-9_%\\-+=]+"))
        }

        /** Host selection per client profile. Exposed for tests. */
        fun hostForClient(profile: ClientProfile): String =
            when (profile.clientName) {
                "WEB_REMIX", "ANDROID_MUSIC" -> ORIGIN_YOUTUBE_MUSIC
                else -> ORIGIN_YOUTUBE
            }

        private const val ORIGIN_YOUTUBE = "https://www.youtube.com"
        private const val ORIGIN_YOUTUBE_MUSIC = "https://music.youtube.com"
        private const val REFERER_YOUTUBE_MUSIC = "https://music.youtube.com/"
        private val VISITOR_DATA_REGEX = Regex("\"visitorData\"\\s*:\\s*\"([^\"]+)\"")
        private const val WEB_REMIX_CONNECT_TIMEOUT_MS = 10_000
        private const val WEB_REMIX_READ_TIMEOUT_MS = 25_000
        private const val WEB_REMIX_MAX_ATTEMPTS = 3
        private const val WEB_REMIX_RETRY_DELAY_MS = 300L

        val WEB_REMIX_PROFILE = ClientProfile(
            key = "WEB_REMIX",
            clientName = "WEB_REMIX",
            clientVersion = "1.20260213.01.00",
            clientId = "67",
            userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
        )

        val STREAM_CLIENTS: List<ClientProfile> = listOf(
            // VISIONOS_1_02 works across all byte ranges (>1 MB) when paired with its Safari User-Agent.
            ClientProfile(
                key = "VISIONOS_1_02",
                clientName = "VISIONOS",
                clientVersion = "1.02",
                clientId = "101",
                userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
                osName = "visionOS",
                osVersion = "26.5.23O471",
                deviceMake = "Apple",
                deviceModel = "RealityDevice17,1"
            ),
            // Fallback clients (ANDROID_VR/IOS may hit 1 MB PO-tokenless cutoff on some tracks/edges).
            ClientProfile(
                key = "ANDROID_VR_1_65_10",
                clientName = "ANDROID_VR",
                clientVersion = "1.65.10",
                clientId = "28",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                osName = "Android",
                osVersion = "12L",
                deviceMake = "Oculus",
                deviceModel = "Quest 3",
                androidSdkVersion = 32
            ),
            ClientProfile(
                key = "ANDROID_VR_1_43_32",
                clientName = "ANDROID_VR",
                clientVersion = "1.43.32",
                clientId = "28",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.43.32 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/107.0.5284.2)",
                osName = "Android",
                osVersion = "12",
                deviceMake = "Oculus",
                deviceModel = "Quest 3",
                androidSdkVersion = 32
            ),
            ClientProfile(
                key = "IOS_21_03_1",
                clientName = "IOS",
                clientVersion = "21.03.1",
                clientId = "5",
                userAgent = "com.google.ios.youtube/21.03.1 (iPhone16,2; U; CPU iOS 18_2 like Mac OS X;)",
                osVersion = "18.2.22C152",
                deviceMake = "Apple",
                deviceModel = "iPhone16,2"
            ),
            ClientProfile(
                key = "IPADOS_21_03_3",
                clientName = "IOS",
                clientVersion = "21.03.3",
                clientId = "5",
                userAgent = "com.google.ios.youtube/21.03.3 (iPad7,6; U; CPU iPadOS 17_7_10 like Mac OS X; en-US)",
                osName = "iPadOS",
                osVersion = "17.7.10.21H450",
                deviceMake = "Apple",
                deviceModel = "iPad7,6"
            ),
            ClientProfile(
                key = "IOS_20_10_4",
                clientName = "IOS",
                clientVersion = "20.10.4",
                clientId = "5",
                userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                deviceMake = "Apple",
                deviceModel = "iPhone16,2"
            ),
            ClientProfile(
                key = "ANDROID_MUSIC_6_37_50",
                clientName = "ANDROID_MUSIC",
                clientVersion = "6.37.50",
                clientId = "73",
                userAgent = "com.google.android.apps.youtube.music/6.37.50 (Linux; U; Android 14) gzip",
                androidSdkVersion = 34
            )
        )

        /** Guest embedded player used only after an age-gate status from normal clients. */
        val EMBEDDED_PROFILE = ClientProfile(
            key = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
            clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
            clientVersion = "2.0",
            clientId = "85",
            userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0",
            embedUrl = "https://www.youtube.com/"
        )

        /** Auth fallback for age-gated tracks only; never used for normal tracks. */
        val AGE_GATE_AUTH_PROFILE = ClientProfile(
            key = "WEB_CREATOR",
            clientName = "WEB_CREATOR",
            clientVersion = "1.20260213.01.00",
            clientId = "62",
            userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
        )

        private val DEFAULT_FALLBACK_PROFILE = ClientProfile(
            key = "DEFAULT",
            clientName = "IOS",
            clientVersion = "21.03.1",
            clientId = "5",
            userAgent = ONLINE_USER_AGENT
        )
    }
}
