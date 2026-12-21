package id.rovadap.core.model

/**
 * Represents a playable local audio track or a CUE-indexed sub-track.
 */
data class AudioTrackItem(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val trackNumber: Int,
    val uriString: String,
    val filePath: String,
    val folderPath: String,
    val fileName: String,
    val durationMs: Long,
    val format: String,
    val sampleRateHz: Int,
    val bitDepth: Int,
    val bitrateKbps: Int,
    val channels: Int,
    val cueStartMs: Long = 0L,
    val cueEndMs: Long = -1L,
    val replayGainTrackDb: Float? = null,
    val replayGainAlbumDb: Float? = null,
    val replayGainTrackPeak: Float? = null,
    val replayGainAlbumPeak: Float? = null,
    val artworkUri: String = ""
) {
    val isCueTrack: Boolean
        get() = cueStartMs > 0L || cueEndMs > 0L
}
