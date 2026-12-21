package id.rovadap.core.scanner

import android.content.Context
import id.rovadap.core.model.AudioPlaylist
import id.rovadap.core.model.AudioTrackItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

/**
 * File-backed playlist manager storing user playlists in filesDir/playlists.json.
 * Accepts a File directly for isolated JVM unit testing.
 */
class PlaylistRepository(private val storageFile: File) {

    constructor(context: Context) : this(File(context.filesDir, PLAYLISTS_FILE_NAME))

    private val lock = Any()
    private val _playlists = MutableStateFlow(loadFromDisk())
    val playlists: StateFlow<List<AudioPlaylist>> = _playlists.asStateFlow()

    fun getPlaylist(id: String): AudioPlaylist? {
        return _playlists.value.firstOrNull { it.id == id }
    }

    fun createPlaylist(name: String, initialTracks: List<AudioTrackItem> = emptyList()): AudioPlaylist {
        val cleanName = name.trim().ifEmpty { "Playlist ${_playlists.value.size + 1}" }
        val newPlaylist = AudioPlaylist(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            tracks = initialTracks.distinctBy { it.id },
            updatedAtMs = System.currentTimeMillis()
        )
        mutateAndPersist { list -> list + newPlaylist }
        return newPlaylist
    }

    fun renamePlaylist(playlistId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        mutateAndPersist { list ->
            list.map { pl ->
                if (pl.id == playlistId) pl.copy(name = clean, updatedAtMs = System.currentTimeMillis()) else pl
            }
        }
    }

    fun deletePlaylist(playlistId: String) {
        mutateAndPersist { list -> list.filterNot { it.id == playlistId } }
    }

    fun addTrackToPlaylist(playlistId: String, track: AudioTrackItem): Boolean {
        return addTracksToPlaylist(playlistId, listOf(track)) > 0
    }

    fun addTracksToPlaylist(playlistId: String, tracksToAdd: List<AudioTrackItem>): Int {
        var addedCount = 0
        mutateAndPersist { list ->
            list.map { pl ->
                if (pl.id != playlistId) {
                    pl
                } else {
                    val existingIds = pl.tracks.map { it.id }.toHashSet()
                    val filtered = tracksToAdd.filter { existingIds.add(it.id) }
                    addedCount = filtered.size
                    if (filtered.isEmpty()) pl
                    else pl.copy(tracks = pl.tracks + filtered, updatedAtMs = System.currentTimeMillis())
                }
            }
        }
        return addedCount
    }

    fun removeTrackFromPlaylist(playlistId: String, trackIndex: Int) {
        mutateAndPersist { list ->
            list.map { pl ->
                if (pl.id != playlistId || trackIndex !in pl.tracks.indices) {
                    pl
                } else {
                    val updated = pl.tracks.toMutableList().apply { removeAt(trackIndex) }
                    pl.copy(tracks = updated, updatedAtMs = System.currentTimeMillis())
                }
            }
        }
    }

    private fun mutateAndPersist(transform: (List<AudioPlaylist>) -> List<AudioPlaylist>) {
        synchronized(lock) {
            val updated = transform(_playlists.value)
            _playlists.value = updated
            try {
                storageFile.parentFile?.mkdirs()
                storageFile.writeText(PlaylistJsonCodec.serializePlaylists(updated), Charsets.UTF_8)
            } catch (_: Throwable) {
            }
        }
    }

    private fun loadFromDisk(): List<AudioPlaylist> {
        if (!storageFile.isFile) return emptyList()
        return try {
            PlaylistJsonCodec.parsePlaylists(storageFile.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    companion object {
        private const val PLAYLISTS_FILE_NAME = "playlists.json"
    }
}
