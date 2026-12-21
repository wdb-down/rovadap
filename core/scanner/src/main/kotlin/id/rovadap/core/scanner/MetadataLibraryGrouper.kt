package id.rovadap.core.scanner

import id.rovadap.core.model.AlbumGroup
import id.rovadap.core.model.ArtistGroup
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.model.GroupedLibrary
import java.util.Locale

/**
 * Pure metadata-based library grouper classifying tracks into:
 * - Albums (>= 2 tracks and not tagged as Single)
 * - Singles (1 track, or album title explicitly tagged Single / - Single / (Single))
 * - Artists (grouped case-insensitively with album/single counts)
 */
object MetadataLibraryGrouper {

    private val SINGLE_TAG_REGEX = Regex(
        """(?i)(?:^|\s|[-(\[])single(?:\s|$|[)\]])"""
    )

    fun groupAll(tracks: List<AudioTrackItem>): GroupedLibrary {
        if (tracks.isEmpty()) return GroupedLibrary()

        val albumBuckets = linkedMapOf<String, MutableList<AudioTrackItem>>()
        val artistBuckets = linkedMapOf<String, MutableList<AudioTrackItem>>()

        for (track in tracks) {
            val rawAlbum = track.album.trim().ifBlank { "Unknown Album" }
            val rawArtist = track.artist.trim().ifBlank { "Unknown Artist" }

            // Separate "Unknown Album" or generic "Single" by artist so unrelated singles don't merge
            val albumKey = if (rawAlbum.equals("Unknown Album", ignoreCase = true) ||
                rawAlbum.equals("Single", ignoreCase = true)
            ) {
                "${rawAlbum.lowercase(Locale.US)}|${rawArtist.lowercase(Locale.US)}"
            } else {
                rawAlbum.lowercase(Locale.US)
            }
            albumBuckets.getOrPut(albumKey) { mutableListOf() }.add(track)

            val artistKey = rawArtist.lowercase(Locale.US)
            artistBuckets.getOrPut(artistKey) { mutableListOf() }.add(track)
        }

        val allReleaseGroups = albumBuckets.entries.map { (key, bucket) ->
            val sortedTracks = bucket.sortedWith(
                compareBy<AudioTrackItem>(
                    { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                    { it.title.lowercase(Locale.US) },
                    { it.fileName.lowercase(Locale.US) }
                )
            )
            val displayAlbum = sortedTracks.first().album.trim().ifBlank { "Unknown Album" }
            val displayArtist = dominantArtist(sortedTracks)
            val isSingle = isSingleRelease(displayAlbum, sortedTracks.size)

            AlbumGroup(
                key = key,
                albumName = displayAlbum,
                artistName = displayArtist,
                tracks = sortedTracks,
                isSingle = isSingle
            )
        }.sortedBy { it.albumName.lowercase(Locale.US) }

        val albums = allReleaseGroups.filter { !it.isSingle }
        val singles = allReleaseGroups.filter { it.isSingle }

        val artists = artistBuckets.entries.map { (key, bucket) ->
            val sortedTracks = bucket.sortedWith(
                compareBy<AudioTrackItem>(
                    { it.album.lowercase(Locale.US) },
                    { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                    { it.title.lowercase(Locale.US) }
                )
            )
            val displayArtist = sortedTracks.first().artist.trim().ifBlank { "Unknown Artist" }

            // Count distinct albums vs singles belonging to this artist
            val artistReleases = sortedTracks.groupBy { t ->
                t.album.trim().ifBlank { "Unknown Album" }.lowercase(Locale.US)
            }
            var artistAlbums = 0
            var artistSingles = 0
            for ((_, releaseTracks) in artistReleases) {
                val relName = releaseTracks.first().album.trim().ifBlank { "Unknown Album" }
                if (isSingleRelease(relName, releaseTracks.size)) {
                    artistSingles++
                } else {
                    artistAlbums++
                }
            }

            ArtistGroup(
                key = key,
                artistName = displayArtist,
                albumCount = artistAlbums,
                singleCount = artistSingles,
                tracks = sortedTracks
            )
        }.sortedBy { it.artistName.lowercase(Locale.US) }

        return GroupedLibrary(albums = albums, singles = singles, artists = artists)
    }

    fun groupArtistReleases(artistGroup: ArtistGroup): List<AlbumGroup> {
        val grouped = groupAll(artistGroup.tracks)
        return (grouped.albums + grouped.singles).sortedBy { it.albumName.lowercase(Locale.US) }
    }

    internal fun isSingleRelease(albumName: String, trackCount: Int): Boolean {
        if (trackCount <= 1) return true
        return SINGLE_TAG_REGEX.containsMatchIn(albumName)
    }

    private fun dominantArtist(tracks: List<AudioTrackItem>): String {
        val counts = linkedMapOf<String, Pair<String, Int>>()
        for (t in tracks) {
            val clean = t.artist.trim().ifBlank { "Unknown Artist" }
            val k = clean.lowercase(Locale.US)
            val prev = counts[k]
            counts[k] = if (prev == null) clean to 1 else prev.first to (prev.second + 1)
        }
        val distinctNonUnknown = counts.keys.filter { it != "unknown artist" }
        if (distinctNonUnknown.size > 3) return "Various Artists"
        return counts.values.maxByOrNull { it.second }?.first ?: "Unknown Artist"
    }
}
