package id.rovadap.core.online

/**
 * Normalizes remote artwork URLs for player display on low-RAM devices.
 * Only lh3.googleusercontent.com URLs are touched; other hosts (including
 * i.ytimg.com) are returned unchanged.
 */
object ArtworkUrlNormalizer {
    private val sizeRegex = Regex("w(\\d+)-h(\\d+)")

    fun normalize(url: String): String {
        val u = url.trim()
        if (u.isBlank()) return u
        if (!u.contains("lh3.googleusercontent.com", ignoreCase = true) &&
            !u.contains("googleusercontent.com", ignoreCase = true)
        ) {
            return u
        }
        return sizeRegex.replace(u) { match ->
            val w = match.groupValues[1].toIntOrNull() ?: 0
            val h = match.groupValues[2].toIntOrNull() ?: 0
            if (maxOf(w, h) < 544) "w544-h544" else match.value
        }
    }
}

fun normalizeArtworkUrl(url: String): String = ArtworkUrlNormalizer.normalize(url)
fun normalizeThumbnailUrl(url: String): String = ArtworkUrlNormalizer.normalize(url)
fun upgradeArtworkUrl(url: String): String = ArtworkUrlNormalizer.normalize(url)
fun upgradeThumbnailUrl(url: String): String = ArtworkUrlNormalizer.normalize(url)
fun upgradeImageUrl(url: String): String = ArtworkUrlNormalizer.normalize(url)
fun toHighResArtworkUrl(url: String): String = ArtworkUrlNormalizer.normalize(url)
fun toHighResThumbnailUrl(url: String): String = ArtworkUrlNormalizer.normalize(url)

// Aliases as extensions on OnlineTrack for convenience.
fun OnlineTrack.normalizedThumbnailUrl(): String = normalizeArtworkUrl(thumbnailUrl)
fun OnlineTrack.upgradedThumbnailUrl(): String = normalizeArtworkUrl(thumbnailUrl)