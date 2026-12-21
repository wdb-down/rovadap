package id.rovadap.core.scanner

import id.rovadap.core.model.AudioTrackItem
import java.util.Locale

/**
 * Pure, fast track search filter matching title, artist, album, fileName, and folderPath.
 */
object TrackSearchEngine {

    fun filterTracks(tracks: List<AudioTrackItem>, query: String): List<AudioTrackItem> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return tracks
        val tokens = q.split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return tracks

        return tracks.filter { track ->
            val title = track.title.lowercase(Locale.US)
            val artist = track.artist.lowercase(Locale.US)
            val album = track.album.lowercase(Locale.US)
            val fileName = track.fileName.lowercase(Locale.US)
            val folder = track.folderPath.lowercase(Locale.US)

            tokens.all { token ->
                title.contains(token) ||
                    artist.contains(token) ||
                    album.contains(token) ||
                    fileName.contains(token) ||
                    folder.contains(token)
            }
        }
    }
}
