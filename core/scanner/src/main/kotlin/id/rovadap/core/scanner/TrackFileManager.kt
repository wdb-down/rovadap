package id.rovadap.core.scanner

import android.content.Context
import android.media.MediaScannerConnection
import id.rovadap.core.model.AudioTrackItem
import java.io.File

/**
 * Handles deleting a track file from shared storage and refreshing MediaStore
 * without modifying anything outside the requested file.
 */
object TrackFileManager {

    fun deleteTrack(context: Context, track: AudioTrackItem): Boolean {
        if (track.filePath.isBlank()) return false
        val file = File(track.filePath)
        if (!file.exists()) {
            refreshMediaStore(context, track.filePath)
            return true
        }
        val deleted = try {
            file.delete()
        } catch (_: Throwable) {
            false
        }
        if (deleted) {
            refreshMediaStore(context, track.filePath)
        }
        return deleted
    }

    private fun refreshMediaStore(context: Context, path: String) {
        try {
            MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
        } catch (_: Throwable) {
        }
    }
}
