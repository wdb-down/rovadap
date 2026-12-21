package id.rovadap.core.model

/**
 * User-managed playlist persisted as lightweight JSON in filesDir.
 */
data class AudioPlaylist(
    val id: String,
    val name: String,
    val tracks: List<AudioTrackItem> = emptyList(),
    val updatedAtMs: Long = 0L
)
