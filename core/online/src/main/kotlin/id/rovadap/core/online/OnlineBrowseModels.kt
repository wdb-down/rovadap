package id.rovadap.core.online

enum class ShelfItemType { SONG, ALBUM, ARTIST, PLAYLIST }

/** Lightweight item inside an online Home shelf / carousel. */
data class OnlineShelfItem(
    val type: ShelfItemType,
    val title: String,
    val subtitle: String = "",
    val browseId: String = "",
    val videoId: String = "",
    val playlistId: String = "",
    val thumbnailUrl: String = "",
    val durationMs: Long = 0L
) {
    fun toOnlineTrack(): OnlineTrack = OnlineTrack(
        videoId = videoId,
        title = title,
        artist = subtitle.ifBlank { "YouTube Music" },
        album = "YouTube Music",
        durationMs = durationMs,
        thumbnailUrl = thumbnailUrl
    )
}

data class OnlineHomeShelf(
    val title: String,
    val items: List<OnlineShelfItem>
)

enum class OnlineBrowseError {
    NETWORK_TIMEOUT,
    NETWORK,
    AUTH_REJECTED,
    EMPTY_LIBRARY,
    UNKNOWN
}

data class OnlineHomeResult(
    val shelves: List<OnlineHomeShelf>,
    val continuation: String? = null,
    val error: OnlineBrowseError? = null
)

data class OnlineAlbumDetail(
    val browseId: String,
    val title: String,
    val artist: String,
    val year: String,
    val thumbnailUrl: String,
    val playlistId: String,
    val tracks: List<OnlineTrack>
)

data class OnlineArtistDetail(
    val browseId: String,
    val name: String,
    val description: String,
    val thumbnailUrl: String,
    val topSongs: List<OnlineTrack>,
    val albums: List<OnlineShelfItem>,
    val radioPlaylistId: String? = null
)
