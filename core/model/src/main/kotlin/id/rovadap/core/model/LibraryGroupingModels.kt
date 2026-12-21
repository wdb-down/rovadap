package id.rovadap.core.model

/**
 * Automatic metadata group for an Album or Single release.
 */
data class AlbumGroup(
    val key: String,
    val albumName: String,
    val artistName: String,
    val tracks: List<AudioTrackItem>,
    val isSingle: Boolean
)

/**
 * Automatic metadata group for an Artist across their Albums, Singles, and Tracks.
 */
data class ArtistGroup(
    val key: String,
    val artistName: String,
    val albumCount: Int,
    val singleCount: Int,
    val tracks: List<AudioTrackItem>
)

/**
 * Complete grouped snapshot of the user's audio library.
 */
data class GroupedLibrary(
    val albums: List<AlbumGroup> = emptyList(),
    val singles: List<AlbumGroup> = emptyList(),
    val artists: List<ArtistGroup> = emptyList()
)
