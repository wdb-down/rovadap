package id.rovadap.core.online

/**
 * A track returned by an online search (YouTube Music via InnerTube).
 * Converted to [id.rovadap.core.model.AudioTrackItem] with uriString
 * "rovadap-ytm://<videoId>" when enqueued for playback.
 */
data class OnlineTrack(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0L,
    val thumbnailUrl: String = ""
) {
    companion object {
        fun normalizeArtworkUrl(url: String): String = id.rovadap.core.online.ArtworkUrlNormalizer.normalize(url)
        fun normalizeThumbnailUrl(url: String): String = normalizeArtworkUrl(url)
        fun upgradeArtworkUrl(url: String): String = normalizeArtworkUrl(url)
        fun upgradeThumbnailUrl(url: String): String = normalizeArtworkUrl(url)
        fun upgradeImageUrl(url: String): String = normalizeArtworkUrl(url)
    }
    fun toAudioTrackItem(): id.rovadap.core.model.AudioTrackItem {
        return id.rovadap.core.model.AudioTrackItem(
            id = videoId.hashCode().toLong(),
            title = title,
            artist = artist,
            album = album.ifBlank { "YouTube Music" },
            trackNumber = 0,
            uriString = "rovadap-ytm://$videoId",
            filePath = "",
            folderPath = "",
            fileName = "",
            durationMs = durationMs,
            format = "OPUS",
            sampleRateHz = 48000,
            bitDepth = 0,
            bitrateKbps = 160,
            channels = 2,
            artworkUri = normalizeArtworkUrl(thumbnailUrl)
        )
    }
}