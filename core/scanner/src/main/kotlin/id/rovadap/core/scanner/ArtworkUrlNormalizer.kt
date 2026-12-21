package id.rovadap.core.scanner

object ArtworkUrlNormalizer {
    private val sizeRegex = Regex("w(\\d+)-h(\\d+)")

    fun normalize(url: String): String {
        val u = url.trim()
        if (u.isBlank()) return u
        if (!u.contains("googleusercontent.com", ignoreCase = true)) return u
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