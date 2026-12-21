package id.rovadap.core.scanner

/**
 * Normalizes track titles coming from embedded metadata or filenames:
 * - strips audio file extensions
 * - replaces underscores with spaces
 * - removes leading track numbers ("01 - ", "1. ", "Track 02 - ")
 * - removes a duplicated "Artist - " prefix
 * - collapses repeated whitespace
 */
object TrackTitleCleaner {

    private val EXTENSION_REGEX = Regex(
        """(?i)\.(flac|wav|alac|m4a|ogg|opus|mp3)$"""
    )

    private val LEADING_TRACK_NUMBER_REGEX = Regex(
        """^\s*(?:track\s*)?0?\d{1,2}\s*[-._)]\s*(?=\S)""",
        RegexOption.IGNORE_CASE
    )

    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun clean(rawTitle: String?, fileName: String = "", artist: String = ""): String {
        val fallbackName = fileName.substringBeforeLast('.', fileName).trim()
        var name = rawTitle?.trim().orEmpty()
        if (name.isBlank()) name = fallbackName

        name = EXTENSION_REGEX.replace(name, "")
        name = name.replace('_', ' ')
        name = LEADING_TRACK_NUMBER_REGEX.replace(name, "")

        val cleanArtist = artist.trim()
        if (cleanArtist.isNotEmpty() && !cleanArtist.equals("Unknown Artist", ignoreCase = true)) {
            val prefix = "$cleanArtist - "
            if (name.length > prefix.length && name.startsWith(prefix, ignoreCase = true)) {
                name = name.substring(prefix.length).trim()
            }
        }

        name = MULTI_SPACE_REGEX.replace(name, " ").trim()
        if (name.isBlank()) {
            return fallbackName.ifBlank { "Unknown Track" }
        }
        return name
    }
}
