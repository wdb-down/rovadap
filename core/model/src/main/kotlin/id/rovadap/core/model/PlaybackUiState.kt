package id.rovadap.core.model

enum class RepeatMode(val label: String) {
    OFF("Repeat Off"),
    ALL("Repeat All"),
    ONE("Repeat One")
}

/**
 * Unified immutable playback state observed by the UI layer.
 */
data class PlaybackUiState(
    val currentTrack: AudioTrackItem? = null,
    val queue: List<AudioTrackItem> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isShuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isConnected: Boolean = false,
    val technicalInfo: AudioTechnicalInfo = AudioTechnicalInfo()
)
