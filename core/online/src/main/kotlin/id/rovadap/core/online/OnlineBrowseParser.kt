package id.rovadap.core.online

import org.json.JSONArray
import org.json.JSONObject

/**
 * Defensive JSON parser for YouTube Music WEB_REMIX browse / next responses.
 * All extractors return safe defaults when the shape changes.
 */
object OnlineBrowseParser {

    private const val MAX_HOME_SHELVES = 6
    private const val MAX_SHELF_ITEMS = 12
    private const val MAX_ALBUM_TRACKS = 200
    private const val MAX_ARTIST_TOP_SONGS = 20
    private const val MAX_ARTIST_ALBUMS = 20
    private const val MAX_SEARCH_ITEMS = 20
    private const val MAX_LIKED_PLAYLISTS = 50
    private const val MAX_DEPTH = 14

    private val YEAR_REGEX = Regex("\\b(19\\d{2}|20\\d{2})\\b")
    private val DURATION_REGEX = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")
    private val DURATION_WORD_REGEX = Regex("^\\d+\\s+(minute|minutes|hour|hours)\\b", RegexOption.IGNORE_CASE)
    private val META_TOKENS = setOf(
        "song", "songs", "video", "album", "albums", "single", "singles",
        "ep", "eps", "playlist", "playlists", "single & ep", "album • single",
        "official", "artist", "topic"
    )

    // ---------------------------------------------------------------- Home

    fun parseHome(json: JSONObject): OnlineHomeResult {
        val rawShelves = mutableListOf<JSONObject>()
        collectShelves(json.opt("contents") ?: json, rawShelves, 0)
        val shelves = mutableListOf<OnlineHomeShelf>()
        val seenShelfSignature = mutableSetOf<String>()

        for (shelf in rawShelves) {
            if (shelves.size >= MAX_HOME_SHELVES) break
            val contents = shelf.optJSONArray("contents") ?: continue
            val items = mutableListOf<OnlineShelfItem>()
            val seenItems = mutableSetOf<String>()
            for (i in 0 until contents.length()) {
                if (items.size >= MAX_SHELF_ITEMS) break
                val el = contents.optJSONObject(i) ?: continue
                val item = parseShelfItem(el) ?: continue
                val key = "${item.type}|${item.videoId}|${item.browseId}|${item.playlistId}|${item.title}"
                if (seenItems.add(key)) items.add(item)
            }
            if (items.isEmpty()) continue
            val title = shelfTitle(shelf).ifBlank { "Rekomendasi" }
            val sig = title + "|" + items.joinToString(",") { it.type.name + it.videoId + it.browseId + it.playlistId + it.title }
            if (!seenShelfSignature.add(sig)) continue
            shelves.add(OnlineHomeShelf(title, items))
        }
        return OnlineHomeResult(shelves, findContinuationToken(json))
    }

    /** Parses song search results (WEB_REMIX) into [OnlineTrack] with clean artist names. */
    fun parseSearchTracks(json: JSONObject): List<OnlineTrack> {
        val out = mutableListOf<OnlineTrack>()
        val seen = mutableSetOf<String>()
        deepWalk(json) { obj ->
            if (out.size >= MAX_SEARCH_ITEMS) return@deepWalk
            val r = obj.optJSONObject("musicResponsiveListItemRenderer") ?: return@deepWalk
            val track = parseTrackFromResponsive(r) ?: return@deepWalk
            if (seen.add(track.videoId)) out.add(track)
        }
        return out
    }

    /** Parses filtered search results (Albums/Artists) into navigable shelf items. */
    fun parseSearchShelfItems(json: JSONObject): List<OnlineShelfItem> {
        val out = mutableListOf<OnlineShelfItem>()
        val seen = mutableSetOf<String>()
        deepWalk(json) { obj ->
            if (out.size >= MAX_SEARCH_ITEMS) return@deepWalk
            val r = obj.optJSONObject("musicResponsiveListItemRenderer") ?: return@deepWalk
            val item = parseResponsiveShelfItem(r) ?: return@deepWalk
            val key = when (item.type) {
                ShelfItemType.ALBUM -> "A|" + item.browseId
                ShelfItemType.ARTIST -> "R|" + item.browseId
                ShelfItemType.PLAYLIST -> "P|" + item.playlistId.ifBlank { item.browseId }
                else -> "S|" + item.videoId
            }
            if (seen.add(key)) out.add(item)
        }
        return out
    }

    private fun shelfTitle(shelf: JSONObject): String {
        val header = shelf.optJSONObject("header")
        val basic = header?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")
        textOf(basic?.optJSONObject("title")).takeIf { it.isNotBlank() }?.let { return it }
        textOf(shelf.optJSONObject("title")).takeIf { it.isNotBlank() }?.let { return it }
        textOf(header?.optJSONObject("musicHeaderRenderer")?.optJSONObject("title")).takeIf { it.isNotBlank() }?.let { return it }
        textOf(header?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")?.optJSONObject("straplineThumbnail")?.optJSONObject("title")).takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }

    private fun collectShelves(node: Any?, out: MutableList<JSONObject>, depth: Int) {
        if (depth > MAX_DEPTH) return
        when (node) {
            is JSONObject -> {
                node.optJSONObject("musicCarouselShelfRenderer")?.let { out.add(it) }
                node.optJSONObject("musicShelfRenderer")?.let { out.add(it) }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "musicCarouselShelfRenderer" || k == "musicShelfRenderer") continue
                    collectShelves(node.opt(k), out, depth + 1)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectShelves(node.opt(i), out, depth + 1)
                }
            }
        }
    }

    private fun parseShelfItem(el: JSONObject): OnlineShelfItem? {
        el.optJSONObject("musicTwoRowItemRenderer")?.let { return parseTwoRowItem(it) }
        el.optJSONObject("musicResponsiveListItemRenderer")?.let { return parseResponsiveShelfItem(it) }
        return null
    }

    private fun parseTwoRowItem(r: JSONObject): OnlineShelfItem? {
        val title = textOf(r.optJSONObject("title"))
        if (title.isBlank()) return null
        val subtitle = textOf(r.optJSONObject("subtitle"))
        val thumb = findBestThumb(r)
        val nav = r.optJSONObject("navigationEndpoint")
        val browseId = nav?.optJSONObject("browseEndpoint")?.optString("browseId", "").orEmpty()
        val watch = nav?.optJSONObject("watchEndpoint")
        val videoId = watch?.optString("videoId", "").orEmpty()
        val watchPlaylistId = watch?.optString("playlistId", "").orEmpty()
        return buildShelfItem(title, subtitle, thumb, browseId, videoId, watchPlaylistId)
    }

    private fun parseResponsiveShelfItem(r: JSONObject): OnlineShelfItem? {
        val title = titleFromFlexColumns(r).ifBlank { textOf(r.optJSONObject("title")) }
        if (title.isBlank()) return null
        val subtitle = subtitleRaw(r)
        val thumb = findBestThumb(r)
        // Prefer the row's own navigationEndpoint; subtitle runs can carry other browseIds
        // (e.g. an album row whose subtitle links to the artist UC... page).
        val primaryNav = r.optJSONObject("navigationEndpoint")
        val browseId = primaryNav?.optJSONObject("browseEndpoint")?.optString("browseId", "")
            .orEmpty().ifBlank { deepFindBrowseId(r).orEmpty() }
        val primaryWatch = primaryNav?.optJSONObject("watchEndpoint")
        val videoId = primaryWatch?.optString("videoId", "").orEmpty()
            .ifBlank { deepFindWatchVideoId(r).orEmpty() }
        val playlistId = primaryWatch?.optString("playlistId", "").orEmpty()
            .ifBlank { deepFindWatchPlaylistId(r).orEmpty() }
        val item = buildShelfItem(title, subtitle, thumb, browseId, videoId, playlistId)
        if (item != null) return item
        if (videoId.isNotBlank()) {
            val (_, _, durationMs) = subtitleParts(r)
            return OnlineShelfItem(
                type = ShelfItemType.SONG,
                title = title,
                subtitle = cleanArtistSubtitle(subtitle),
                videoId = videoId,
                thumbnailUrl = thumb,
                durationMs = durationMs
            )
        }
        return null
    }

    private fun buildShelfItem(
        title: String,
        subtitle: String,
        thumb: String,
        browseId: String,
        videoId: String,
        watchPlaylistId: String
    ): OnlineShelfItem? {
        when {
            browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_") -> {
                return OnlineShelfItem(
                    type = ShelfItemType.ALBUM,
                    title = title,
                    subtitle = cleanSubtitle(subtitle),
                    browseId = browseId,
                    playlistId = if (browseId.startsWith("OLAK5uy_")) browseId else watchPlaylistId,
                    thumbnailUrl = thumb
                )
            }
            browseId.startsWith("UC") -> {
                return OnlineShelfItem(
                    type = ShelfItemType.ARTIST,
                    title = title,
                    subtitle = cleanSubtitle(subtitle),
                    browseId = browseId,
                    thumbnailUrl = thumb
                )
            }
            browseId.startsWith("VL") -> {
                val pid = browseId.removePrefix("VL")
                return OnlineShelfItem(
                    type = ShelfItemType.PLAYLIST,
                    title = title,
                    subtitle = cleanSubtitle(subtitle),
                    browseId = browseId,
                    playlistId = pid,
                    thumbnailUrl = thumb
                )
            }
            browseId.startsWith("MPSPP") || browseId.startsWith("RD") -> {
                return OnlineShelfItem(
                    type = ShelfItemType.PLAYLIST,
                    title = title,
                    subtitle = cleanSubtitle(subtitle),
                    browseId = browseId,
                    playlistId = browseId.removePrefix("VL"),
                    thumbnailUrl = thumb
                )
            }
            videoId.isNotBlank() -> {
                return OnlineShelfItem(
                    type = ShelfItemType.SONG,
                    title = title,
                    subtitle = cleanArtistSubtitle(subtitle),
                    videoId = videoId,
                    playlistId = watchPlaylistId,
                    thumbnailUrl = thumb
                )
            }
            watchPlaylistId.isNotBlank() -> {
                return OnlineShelfItem(
                    type = ShelfItemType.PLAYLIST,
                    title = title,
                    subtitle = cleanSubtitle(subtitle),
                    playlistId = watchPlaylistId.removePrefix("VL"),
                    thumbnailUrl = thumb
                )
            }
        }
        return null
    }

    // ---------------------------------------------------------------- Library

    /**
     * Parses `FEmusic_liked_playlists` into lightweight playlists.
     * Keeps user playlists and Liked Music (`VLLM`), deduplicated by browse/playlist id.
     */
    fun parseLikedPlaylists(json: JSONObject): List<OnlineShelfItem> {
        val out = mutableListOf<OnlineShelfItem>()
        val seen = mutableSetOf<String>()

        fun isValidPlaylistBrowseId(browseId: String): Boolean =
            browseId.startsWith("VL") || browseId.startsWith("RD") ||
                browseId.startsWith("MPSPP") || browseId.startsWith("MPREb_") ||
                browseId.startsWith("OLAK5uy_")

        fun addItem(item: OnlineShelfItem?) {
            if (item == null || out.size >= MAX_LIKED_PLAYLISTS) return
            if (item.type != ShelfItemType.PLAYLIST && item.type != ShelfItemType.ALBUM) return
            // Skip the "New playlist" action card: it has no valid playlist browseId.
            if (!isValidPlaylistBrowseId(item.browseId)) return
            val title = item.title.trim()
            if (title.equals("New playlist", ignoreCase = true) ||
                title.equals("Playlist baru", ignoreCase = true)
            ) return
            val key = item.browseId
            if (seen.add(key)) out.add(item)
        }

        fun addContents(contents: JSONArray?) {
            if (contents == null) return
            for (i in 0 until contents.length()) {
                if (out.size >= MAX_LIKED_PLAYLISTS) return
                val el = contents.optJSONObject(i) ?: continue
                addItem(el.optJSONObject("musicTwoRowItemRenderer")?.let { parseTwoRowItem(it) })
                addItem(el.optJSONObject("musicResponsiveListItemRenderer")?.let { parseResponsiveShelfItem(it) })
            }
        }

        fun walk(node: Any?, depth: Int) {
            if (depth > MAX_DEPTH || out.size >= MAX_LIKED_PLAYLISTS) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("gridRenderer")?.optJSONArray("items")?.let { addContents(it) }
                    node.optJSONObject("musicShelfRenderer")?.optJSONArray("contents")?.let { addContents(it) }
                    node.optJSONObject("musicCarouselShelfRenderer")?.optJSONArray("contents")?.let { addContents(it) }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        walk(node.opt(keys.next()), depth + 1)
                        if (out.size >= MAX_LIKED_PLAYLISTS) return
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        walk(node.opt(i), depth + 1)
                        if (out.size >= MAX_LIKED_PLAYLISTS) return
                    }
                }
            }
        }

        walk(json, 0)
        if (out.isEmpty()) {
            // Fallback shape: bare musicTwoRowItemRenderer elsewhere in the response.
            deepWalk(json) { obj ->
                if (out.size >= MAX_LIKED_PLAYLISTS) return@deepWalk
                addItem(obj.optJSONObject("musicTwoRowItemRenderer")?.let { parseTwoRowItem(it) })
            }
        }
        return out
    }

    // ---------------------------------------------------------------- Album

    fun parseAlbum(json: JSONObject, browseId: String): OnlineAlbumDetail? {
        val header = findFirstRenderer(
            json,
            listOf(
                "musicResponsiveHeaderRenderer",
                "musicDetailHeaderRenderer",
                "musicImmersiveHeaderRenderer",
                "musicVisualHeaderRenderer"
            )
        )
        val title = textOf(header?.optJSONObject("title"))
        val headerText = headerSearchText(header)
        // Album headers put the artist in straplineTextOne; subtitle only has "Album • year".
        val straplineArtist = textOf(header?.optJSONObject("straplineTextOne"))
        val artist = straplineArtist.ifBlank { extractArtistFromHeader(header, headerText) }
        val year = YEAR_REGEX.find(headerText)?.value.orEmpty()
        val thumb = findBestThumb(header, preferMedium = false).ifBlank { deepFindThumb(header) }
        val rawPlaylistId = deepFindPlaylistId(header, listOf("OLAK5uy_", "RD", "VL"))
            .ifBlank { deepFindPlaylistId(json, listOf("OLAK5uy_")) }
        val playlistId = when {
            rawPlaylistId.startsWith("VL") -> rawPlaylistId.removePrefix("VL")
            rawPlaylistId.isNotBlank() -> rawPlaylistId
            browseId.startsWith("OLAK5uy_") -> browseId
            else -> ""
        }

        val rawTracks = collectAlbumTracks(json, title, artist)
        val albumThumb = thumb.ifBlank { rawTracks.firstOrNull()?.thumbnailUrl.orEmpty() }
        val tracks = rawTracks.map { t ->
            if (t.thumbnailUrl.isBlank()) t.copy(thumbnailUrl = albumThumb) else t
        }
        if (title.isBlank() && tracks.isEmpty()) return null
        return OnlineAlbumDetail(
            browseId = browseId,
            title = title.ifBlank { tracks.firstOrNull()?.album.orEmpty().ifBlank { "Album" } },
            artist = artist.ifBlank { tracks.firstOrNull()?.artist.orEmpty().ifBlank { "Unknown Artist" } },
            year = year,
            thumbnailUrl = albumThumb,
            playlistId = playlistId,
            tracks = tracks
        )
    }

    private fun collectAlbumTracks(json: JSONObject, albumTitle: String, artist: String): List<OnlineTrack> {
        val tracks = mutableListOf<OnlineTrack>()
        val seen = mutableSetOf<String>()

        val shelves = mutableListOf<JSONObject>()
        collectShelvesForDetail(json, shelves, 0)
        for (shelf in shelves) {
            if (tracks.isNotEmpty()) break
            val contents = shelf.optJSONArray("contents") ?: continue
            for (i in 0 until contents.length()) {
                if (tracks.size >= MAX_ALBUM_TRACKS) break
                val item = contents.optJSONObject(i)?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                val track = parseTrackFromResponsive(item, albumTitle, artist) ?: continue
                if (seen.add(track.videoId)) tracks.add(track)
            }
        }
        if (tracks.isEmpty()) {
            deepWalk(json) { obj ->
                val item = obj.optJSONObject("musicResponsiveListItemRenderer") ?: return@deepWalk
                if (tracks.size >= MAX_ALBUM_TRACKS) return@deepWalk
                val track = parseTrackFromResponsive(item, albumTitle, artist) ?: return@deepWalk
                if (seen.add(track.videoId)) tracks.add(track)
            }
        }
        return tracks
    }

    // ---------------------------------------------------------------- Artist

    fun parseArtist(json: JSONObject, browseId: String): OnlineArtistDetail? {
        val header = findFirstRenderer(
            json,
            listOf(
                "musicImmersiveHeaderRenderer",
                "musicVisualHeaderRenderer",
                "musicResponsiveHeaderRenderer",
                "musicDetailHeaderRenderer"
            )
        )
        val name = textOf(header?.optJSONObject("title"))
            .ifBlank { textOf(header?.optJSONObject("title")?.optJSONObject("musicImmersiveHeaderRenderer")) }
        val description = textOf(header?.optJSONObject("description"))
            .ifBlank { deepFindDescription(header) }
            .take(300)
        val thumb = findBestThumb(header, preferMedium = false).ifBlank { deepFindThumb(header) }
        val radioPlaylistId = deepFindPlaylistId(header, listOf("RDEM", "RDCLAK", "RDAMVM", "RD"))
            .takeIf { it.isNotBlank() }

        val topSongs = mutableListOf<OnlineTrack>()
        val seenSongIds = mutableSetOf<String>()
        val albums = mutableListOf<OnlineShelfItem>()
        val seenAlbumIds = mutableSetOf<String>()
        val fallbackSongs = mutableListOf<OnlineTrack>()
        val fallbackAlbums = mutableListOf<OnlineShelfItem>()

        val shelves = mutableListOf<JSONObject>()
        collectShelvesForDetail(json, shelves, 0)
        for (shelf in shelves) {
            val titleLower = shelfTitle(shelf).lowercase()
            val contents = shelf.optJSONArray("contents") ?: continue
            val songLike = titleLower.contains("song") || titleLower.contains("popular") ||
                titleLower.contains("hit") || titleLower.contains("top")
            val albumLike = titleLower.contains("album") || titleLower.contains("single") ||
                titleLower.contains("ep") || titleLower.contains("release")

            for (i in 0 until contents.length()) {
                val el = contents.optJSONObject(i) ?: continue
                val twoRow = el.optJSONObject("musicTwoRowItemRenderer")
                if (twoRow != null) {
                    val item = parseTwoRowItem(twoRow) ?: continue
                    if (item.type == ShelfItemType.ALBUM) {
                        if (albumLike) {
                            if (albums.size < MAX_ARTIST_ALBUMS && seenAlbumIds.add(item.browseId.ifBlank { item.title })) {
                                albums.add(item)
                            }
                        } else if (fallbackAlbums.size < MAX_ARTIST_ALBUMS &&
                            seenAlbumIds.add(item.browseId.ifBlank { item.title })
                        ) {
                            fallbackAlbums.add(item)
                        }
                    }
                    continue
                }
                val responsive = el.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                val track = parseTrackFromResponsive(responsive, "", name) ?: continue
                if (songLike) {
                    if (topSongs.size < MAX_ARTIST_TOP_SONGS && seenSongIds.add(track.videoId)) {
                        topSongs.add(track)
                    }
                } else if (fallbackSongs.size < MAX_ARTIST_TOP_SONGS && seenSongIds.add(track.videoId)) {
                    fallbackSongs.add(track)
                }
            }
        }
        if (topSongs.isEmpty()) topSongs.addAll(fallbackSongs)
        if (albums.isEmpty()) {
            fallbackAlbums.forEach { item ->
                if (albums.size < MAX_ARTIST_ALBUMS) albums.add(item)
            }
        }
        val artistThumb = thumb.ifBlank { topSongs.firstOrNull()?.thumbnailUrl.orEmpty() }
        val inheritedTopSongs = topSongs.map { t ->
            if (t.thumbnailUrl.isBlank()) t.copy(thumbnailUrl = artistThumb) else t
        }
        if (name.isBlank() && inheritedTopSongs.isEmpty() && albums.isEmpty()) return null
        return OnlineArtistDetail(
            browseId = browseId,
            name = name.ifBlank { "Artist" },
            description = description,
            thumbnailUrl = artistThumb,
            topSongs = inheritedTopSongs,
            albums = albums,
            radioPlaylistId = radioPlaylistId
        )
    }

    // ---------------------------------------------------------------- Radio

    fun parseRadio(
        json: JSONObject,
        seedVideoId: String,
        existingVideoIds: Set<String>,
        limit: Int = 20
    ): List<OnlineTrack> {
        val cap = limit.coerceIn(1, 20)
        val out = mutableListOf<OnlineTrack>()
        val seen = mutableSetOf<String>()

        fun add(track: OnlineTrack?) {
            if (track == null || out.size >= cap) return
            val id = track.videoId
            if (id.isBlank() || id == seedVideoId || id in existingVideoIds) return
            if (seen.add(id)) out.add(track)
        }

        deepWalk(json) { obj ->
            obj.optJSONObject("playlistPanelVideoRenderer")?.let { add(parsePlaylistPanelVideo(it)) }
            obj.optJSONObject("automixPlaylistVideoRenderer")?.let { add(parseAutomixVideo(it)) }
        }
        if (out.isEmpty()) {
            deepWalk(json) { obj ->
                obj.optJSONObject("musicResponsiveListItemRenderer")?.let { add(parseTrackFromResponsive(it)) }
                obj.optJSONObject("compactVideoRenderer")?.let { add(parseCompactVideo(it)) }
            }
        }
        return out.take(cap)
    }

    private fun parsePlaylistPanelVideo(r: JSONObject): OnlineTrack? {
        val videoId = r.optString("videoId", "").ifBlank { deepFindWatchVideoId(r).orEmpty() }
        if (videoId.isBlank()) return null
        val title = textOf(r.optJSONObject("title"))
        if (title.isBlank()) return null
        val byline = textOf(r.optJSONObject("longBylineText")).ifBlank { textOf(r.optJSONObject("shortBylineText")) }
        val artist = byline.split("•").map { it.trim() }.firstOrNull { it.isNotEmpty() && !isMetaToken(it) }
            ?: "Unknown Artist"
        val thumb = findBestThumb(r)
        val duration = parseDurationMs(textOf(r.optJSONObject("lengthText")))
        return OnlineTrack(
            videoId = videoId,
            title = title,
            artist = artist,
            album = "YouTube Music",
            durationMs = duration,
            thumbnailUrl = thumb
        )
    }

    private fun parseAutomixVideo(r: JSONObject): OnlineTrack? {
        val videoId = deepFindWatchVideoId(r).orEmpty()
        if (videoId.isBlank()) return null
        val title = textOf(r.optJSONObject("title")).ifBlank { textOf(r.optJSONObject("headline")) }
        if (title.isBlank()) return null
        val byline = textOf(r.optJSONObject("longBylineText")).ifBlank { textOf(r.optJSONObject("shortBylineText")) }
        val artist = byline.split("•").map { it.trim() }.firstOrNull { it.isNotEmpty() && !isMetaToken(it) }
            ?: "Unknown Artist"
        return OnlineTrack(
            videoId = videoId,
            title = title,
            artist = artist,
            album = "YouTube Music",
            durationMs = parseDurationMs(textOf(r.optJSONObject("lengthText"))),
            thumbnailUrl = findBestThumb(r)
        )
    }

    private fun parseCompactVideo(r: JSONObject): OnlineTrack? {
        val videoId = r.optString("videoId", "").ifBlank { deepFindWatchVideoId(r).orEmpty() }
        if (videoId.isBlank()) return null
        val title = textOf(r.optJSONObject("title"))
        if (title.isBlank()) return null
        val byline = textOf(r.optJSONObject("longBylineText")).ifBlank { textOf(r.optJSONObject("shortBylineText")) }
        val artist = byline.split("•").map { it.trim() }.firstOrNull { it.isNotEmpty() && !isMetaToken(it) }
            ?: "Unknown Artist"
        return OnlineTrack(
            videoId = videoId,
            title = title,
            artist = artist,
            album = "YouTube Music",
            durationMs = parseDurationMs(textOf(r.optJSONObject("lengthText"))),
            thumbnailUrl = findBestThumb(r)
        )
    }

    // ---------------------------------------------------------------- Shared track extraction

    private fun parseTrackFromResponsive(
        r: JSONObject,
        fallbackAlbum: String = "",
        fallbackArtist: String = ""
    ): OnlineTrack? {
        val videoId = deepFindWatchVideoId(r) ?: return null
        val title = titleFromFlexColumns(r).ifBlank { textOf(r.optJSONObject("title")) }
        if (title.isBlank()) return null
        val (artistRaw, albumRaw, duration) = subtitleParts(r)
        val artist = artistRaw.ifBlank { fallbackArtist }.ifBlank { "Unknown Artist" }
        val album = albumRaw.ifBlank { fallbackAlbum }
        return OnlineTrack(
            videoId = videoId,
            title = title,
            artist = artist,
            album = album,
            durationMs = duration,
            thumbnailUrl = findBestThumb(r)
        )
    }

    private fun titleFromFlexColumns(r: JSONObject): String {
        val flex = r.optJSONArray("flexColumns") ?: return ""
        val col = flex.optJSONObject(0) ?: return ""
        val text = col.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
            ?: return ""
        return textOf(text)
    }

    private fun subtitleRaw(r: JSONObject): String {
        val flex = r.optJSONArray("flexColumns")
        if (flex != null && flex.length() > 1) {
            val col = flex.optJSONObject(1)
            val text = col?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")
            val s = textOf(text)
            if (s.isNotBlank()) return s
        }
        textOf(r.optJSONObject("subtitle")).takeIf { it.isNotBlank() }?.let { return it }
        textOf(r.optJSONObject("longBylineText")).takeIf { it.isNotBlank() }?.let { return it }
        textOf(r.optJSONObject("shortBylineText")).takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }

    private data class SubtitleParts(val artist: String, val album: String, val durationMs: Long)

    private fun subtitleParts(r: JSONObject): SubtitleParts {
        val raw = subtitleRaw(r)
        val parts = raw.split("•").map { it.trim() }.filter { it.isNotEmpty() }
        var artist = ""
        var album = ""
        var duration = 0L
        for (p in parts) {
            if (duration == 0L && DURATION_REGEX.matches(p)) {
                duration = parseDurationMs(p)
                continue
            }
            if (isMetaToken(p)) continue
            if (artist.isEmpty()) artist = p else if (album.isEmpty()) album = p
        }
        return SubtitleParts(artist, album, duration)
    }

    private fun cleanArtistSubtitle(subtitle: String): String {
        return subtitle.split("•").map { it.trim() }.firstOrNull { it.isNotEmpty() && !isMetaToken(it) && !DURATION_REGEX.matches(it) }
            .orEmpty()
    }

    private fun cleanSubtitle(subtitle: String): String =
        subtitle.split("•").map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" • ")

    private fun isMetaToken(token: String): Boolean {
        val lower = token.trim().lowercase()
        if (lower in META_TOKENS) return true
        if (YEAR_REGEX.matches(token.trim())) return true
        if (lower.endsWith(" views") || lower.endsWith(" plays") || lower.endsWith(" songs") || lower.endsWith(" track")) return true
        if (DURATION_WORD_REGEX.containsMatchIn(token.trim())) return true
        return false
    }

    private fun parseDurationMs(text: String): Long {
        val t = text.trim()
        if (!DURATION_REGEX.matches(t)) return 0L
        return try {
            var total = 0L
            for (part in t.split(":")) total = total * 60 + part.toLong()
            total * 1000L
        } catch (_: Throwable) {
            0L
        }
    }

    // ---------------------------------------------------------------- Header helpers

    private fun headerSearchText(header: JSONObject?): String {
        if (header == null) return ""
        val candidates = listOf(
            header.optJSONObject("subtitle"),
            header.optJSONObject("secondSubtitle"),
            header.optJSONObject("straplineTextOne"),
            header.optJSONObject("straplineTextTwo"),
            header.optJSONObject("description")
        )
        return candidates.map { textOf(it) }.filter { it.isNotBlank() }.joinToString(" • ")
    }

    private fun extractArtistFromHeader(header: JSONObject?, headerText: String): String {
        if (header != null) {
            val sub = header.optJSONObject("subtitle")
            val runs = sub?.optJSONArray("runs")
            if (runs != null) {
                // Prefer the run that links to an artist page (browseId UC...).
                for (i in 0 until runs.length()) {
                    val run = runs.optJSONObject(i) ?: continue
                    val bid = run.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
                        ?.optString("browseId", "").orEmpty()
                    val txt = run.optString("text", "").trim()
                    if (bid.startsWith("UC") && txt.isNotBlank() && !isMetaToken(txt)) return txt
                }
                for (i in 0 until runs.length()) {
                    val txt = runs.optJSONObject(i)?.optString("text", "").orEmpty().trim()
                    if (txt.isBlank() || txt == "•" || isMetaToken(txt)) continue
                    return txt
                }
            }
        }
        return headerText.split("•")
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !isMetaToken(it) && !DURATION_REGEX.matches(it) }
            .orEmpty()
    }

    private fun deepFindDescription(header: JSONObject?): String {
        val desc = header?.optJSONObject("description") ?: return ""
        textOf(desc).takeIf { it.isNotBlank() }?.let { return it }
        val shelf = desc.optJSONObject("musicDescriptionShelfRenderer") ?: return ""
        return textOf(shelf.optJSONObject("description")).ifBlank { textOf(shelf.optJSONObject("subtitle")) }
    }

    // ---------------------------------------------------------------- Deep search helpers

    private fun findFirstRenderer(node: Any?, keys: List<String>): JSONObject? {
        var result: JSONObject? = null
        deepWalkWithStop(node, 0) { obj ->
            if (result != null) return@deepWalkWithStop true
            for (k in keys) {
                obj.optJSONObject(k)?.let {
                    result = it
                    return@deepWalkWithStop true
                }
            }
            false
        }
        return result
    }

    private fun collectShelvesForDetail(node: Any?, out: MutableList<JSONObject>, depth: Int) {
        if (depth > MAX_DEPTH) return
        when (node) {
            is JSONObject -> {
                node.optJSONObject("musicShelfRenderer")?.let { out.add(it) }
                node.optJSONObject("musicCarouselShelfRenderer")?.let { out.add(it) }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "musicShelfRenderer" || k == "musicCarouselShelfRenderer") continue
                    collectShelvesForDetail(node.opt(k), out, depth + 1)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) collectShelvesForDetail(node.opt(i), out, depth + 1)
        }
    }

    private fun findContinuationToken(json: JSONObject): String? {
        var token: String? = null
        deepWalkWithStop(json, 0) { obj ->
            if (token != null) return@deepWalkWithStop true
            val t = obj.optJSONObject("continuationCommand")?.optString("token", "")
            if (!t.isNullOrBlank()) {
                token = t
                return@deepWalkWithStop true
            }
            false
        }
        return token
    }

    private fun deepFindWatchVideoId(obj: Any?): String? {
        return deepFindFirst(obj) { o ->
            o.optJSONObject("watchEndpoint")?.optString("videoId", "")
        }
    }

    private fun deepFindBrowseId(obj: Any?): String? {
        return deepFindFirst(obj) { o ->
            o.optJSONObject("browseEndpoint")?.optString("browseId", "")
        }
    }

    private fun deepFindWatchPlaylistId(obj: Any?): String? {
        return deepFindFirst(obj) { o ->
            val watch = o.optJSONObject("watchEndpoint")?.optString("playlistId", "").orEmpty()
            if (watch.isNotBlank()) watch
            else o.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId", "").orEmpty()
        }
    }

    private fun deepFindPlaylistId(obj: Any?, preferPrefixes: List<String>): String {
        val found = mutableListOf<String>()
        deepWalk(obj, 0) { o ->
            o.optJSONObject("watchEndpoint")?.optString("playlistId", "")?.takeIf { it.isNotBlank() }?.let { found.add(it) }
            o.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId", "")?.takeIf { it.isNotBlank() }?.let { found.add(it) }
        }
        for (prefix in preferPrefixes) {
            found.firstOrNull { it.startsWith(prefix) }?.let { return it }
        }
        return found.firstOrNull().orEmpty()
    }

    private fun deepFindFirst(obj: Any?, depth: Int = 0, extract: (JSONObject) -> String?): String? {
        if (obj == null || depth > 10) return null
        when (obj) {
            is JSONObject -> {
                extract(obj)?.takeIf { it.isNotBlank() }?.let { return it }
                val keys = obj.keys()
                while (keys.hasNext()) {
                    deepFindFirst(obj.opt(keys.next()), depth + 1, extract)?.let { return it }
                }
            }
            is JSONArray -> {
                for (i in 0 until obj.length()) {
                    deepFindFirst(obj.opt(i), depth + 1, extract)?.let { return it }
                }
            }
        }
        return null
    }

    private fun deepWalk(node: Any?, depth: Int = 0, visit: (JSONObject) -> Unit) {
        if (node == null || depth > MAX_DEPTH) return
        when (node) {
            is JSONObject -> {
                visit(node)
                val keys = node.keys()
                while (keys.hasNext()) {
                    deepWalk(node.opt(keys.next()), depth + 1, visit)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) deepWalk(node.opt(i), depth + 1, visit)
        }
    }

    private fun deepWalkWithStop(node: Any?, depth: Int = 0, visit: (JSONObject) -> Boolean) {
        if (node == null || depth > MAX_DEPTH) return
        when (node) {
            is JSONObject -> {
                if (visit(node)) return
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    deepWalkWithStop(node.opt(k), depth + 1, visit)
                    if (k == "continuationCommand") return
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) deepWalkWithStop(node.opt(i), depth + 1, visit)
            }
        }
    }

    // ---------------------------------------------------------------- Text & thumb helpers

    private fun textOf(node: JSONObject?): String {
        if (node == null) return ""
        val simple = node.optString("simpleText", "")
        if (simple.isNotBlank()) return simple.trim()
        val runs = node.optJSONArray("runs")
        if (runs != null) {
            val sb = StringBuilder()
            for (i in 0 until runs.length()) {
                sb.append(runs.optJSONObject(i)?.optString("text", "").orEmpty())
            }
            val joined = sb.toString().trim()
            if (joined.isNotEmpty()) return joined
        }
        val text = node.optString("text", "")
        if (text.isNotBlank()) return text.trim()
        return ""
    }

    /**
     * Extracts a thumbnail URL from every known YouTube Music shape:
     * `thumbnail.thumbnails`, `thumbnail.musicThumbnailRenderer.thumbnail.thumbnails`,
     * `thumbnailRenderer.musicThumbnailRenderer.thumbnail.thumbnails` (used by
     * musicTwoRowItemRenderer shelf cards), and `musicThumbnailRenderer.thumbnails`.
     */
    private fun findBestThumb(obj: JSONObject?, preferMedium: Boolean = true): String {
        if (obj == null) return ""
        val containers = listOfNotNull(
            obj.optJSONObject("thumbnail"),
            obj.optJSONObject("thumbnailRenderer")
        )
        for (container in containers) {
            val arr = thumbArrayFrom(container)
            val url = bestThumbFromArray(arr, preferMedium)
            if (url.isNotBlank()) return url
        }
        return ""
    }

    private fun thumbArrayFrom(container: JSONObject): JSONArray? {
        container.optJSONArray("thumbnails")?.let { return it }
        val musicThumb = container.optJSONObject("musicThumbnailRenderer") ?: return null
        return musicThumb.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            ?: musicThumb.optJSONArray("thumbnails")
    }

    /**
     * Picks the size closest to 180..240 px for list cards (no 544 px upscale).
     * Header/hero art calls this with [preferMedium] = false to keep the largest size.
     */
    private fun bestThumbFromArray(arr: JSONArray?, preferMedium: Boolean = true): String {
        if (arr == null) return ""
        var best = ""
        var bestSize = -1
        var bestScore = Int.MAX_VALUE
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = normalizeThumbUrl(o.optString("url", ""))
            if (url.isBlank()) continue
            val w = o.optInt("width", 0)
            val h = o.optInt("height", 0)
            val size = if (w > 0) w else h
            val score = if (!preferMedium) {
                if (size > bestSize) -size else Int.MAX_VALUE
            } else if (size > 0) {
                Math.abs(size - 210)
            } else {
                Int.MAX_VALUE - 1
            }
            if (score < bestScore) {
                best = url
                bestSize = size
                bestScore = score
            }
        }
        return best
    }

    private fun normalizeThumbUrl(url: String): String {
        val u = url.trim()
        return when {
            u.startsWith("//") -> "https:$u"
            else -> u
        }
    }

    private fun deepFindThumb(obj: Any?, depth: Int = 0): String {
        if (obj == null || depth > 8) return ""
        when (obj) {
            is JSONObject -> {
                for (k in obj.keys()) {
                    if (k == "thumbnail" || k == "thumbnailRenderer") {
                        val t = obj.optJSONObject(k) ?: continue
                        val url = bestThumbFromArray(thumbArrayFrom(t))
                        if (url.isNotBlank()) return url
                    }
                }
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val url = deepFindThumb(obj.opt(keys.next()), depth + 1)
                    if (url.isNotBlank()) return url
                }
            }
            is JSONArray -> {
                for (i in 0 until obj.length()) {
                    val url = deepFindThumb(obj.opt(i), depth + 1)
                    if (url.isNotBlank()) return url
                }
            }
        }
        return ""
    }
}
