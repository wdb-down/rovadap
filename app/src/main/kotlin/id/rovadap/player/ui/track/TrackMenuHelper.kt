package id.rovadap.player.ui.track

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import id.rovadap.core.model.AudioPlaylist
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.scanner.LibraryTracksLoader
import id.rovadap.core.scanner.TrackFileManager
import id.rovadap.core.scanner.TrackTitleCleaner
import id.rovadap.player.RovaDapApp
import id.rovadap.player.ui.playlist.PlaylistDialogHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Shared per-track action menu (Play, Play next, Play album, Add to queue,
 * Add to playlist, More by artist, Set as ringtone, Delete) used in both the
 * library browser and Dedicated DAP Mode queue/search sheet.
 */
object TrackMenuHelper {

    fun showTrackMenu(
        anchor: View,
        context: Context,
        app: RovaDapApp,
        track: AudioTrackItem,
        scope: CoroutineScope,
        currentListTracks: List<AudioTrackItem> = emptyList(),
        activePlaylist: AudioPlaylist? = null,
        playlistTrackIndex: Int = -1,
        onPlayNow: (() -> Unit)? = null,
        onPlayAlbum: (() -> Unit)? = null,
        onMoreByArtist: (() -> Unit)? = null,
        onDeleted: (() -> Unit)? = null
    ) {
        val menu = PopupMenu(context, anchor)
        menu.menu.add(0, MENU_PLAY, 0, "Putar")
        menu.menu.add(0, MENU_PLAY_NEXT, 1, "Putar selanjutnya")
        menu.menu.add(0, MENU_PLAY_ALBUM, 2, "Putar album")
        menu.menu.add(0, MENU_ADD_QUEUE, 3, "Tambahkan ke antrean")
        menu.menu.add(0, MENU_ADD_PLAYLIST, 4, "Tambahkan ke daftar putar")
        menu.menu.add(0, MENU_MORE_ARTIST, 5, "Lebih banyak oleh artis")
        menu.menu.add(0, MENU_RINGTONE, 6, "Gunakan sebagai nada dering")
        if (activePlaylist != null && playlistTrackIndex >= 0) {
            menu.menu.add(0, MENU_REMOVE_PLAYLIST, 7, "Hapus dari daftar putar")
        }
        menu.menu.add(0, MENU_DELETE, 8, "Hapus")

        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_PLAY -> {
                    if (onPlayNow != null) {
                        onPlayNow()
                    } else {
                        app.playerRepository.playQueue(listOf(track), 0)
                    }
                }
                MENU_PLAY_NEXT -> {
                    app.playerRepository.playNext(track)
                    Toast.makeText(context, "Diputar selanjutnya: ${cleanTitle(track)}", Toast.LENGTH_SHORT).show()
                }
                MENU_PLAY_ALBUM -> {
                    if (onPlayAlbum != null) {
                        onPlayAlbum()
                    } else {
                        scope.launch { playAlbumFromLibrary(app, track) }
                    }
                }
                MENU_ADD_QUEUE -> {
                    app.playerRepository.addToQueue(track)
                    Toast.makeText(context, "Ditambahkan ke antrean", Toast.LENGTH_SHORT).show()
                }
                MENU_ADD_PLAYLIST -> {
                    PlaylistDialogHelper.showAddTracksToPlaylistDialog(
                        context,
                        app.playlistRepository,
                        listOf(track)
                    )
                }
                MENU_MORE_ARTIST -> {
                    if (onMoreByArtist != null) {
                        onMoreByArtist()
                    } else {
                        scope.launch { playMoreByArtistFromLibrary(app, track) }
                    }
                }
                MENU_RINGTONE -> setAsRingtone(context, track)
                MENU_REMOVE_PLAYLIST -> {
                    activePlaylist?.let { pl ->
                        app.playlistRepository.removeTrackFromPlaylist(pl.id, playlistTrackIndex)
                        Toast.makeText(context, "Dihapus dari daftar putar", Toast.LENGTH_SHORT).show()
                    }
                }
                MENU_DELETE -> confirmDeleteTrack(context, app, track, onDeleted)
            }
            true
        }
        menu.show()
    }

    private fun cleanTitle(track: AudioTrackItem): String =
        TrackTitleCleaner.clean(track.title, track.fileName, track.artist)

    private suspend fun playAlbumFromLibrary(app: RovaDapApp, track: AudioTrackItem) {
        val all = loadLibrary(app)
        val albumName = track.album.trim()
        val artistName = track.artist.trim()
        val isGeneric = albumName.isBlank() ||
            albumName.equals("Unknown Album", ignoreCase = true) ||
            albumName.equals("Single", ignoreCase = true)
        val albumTracks = all.filter { t ->
            t.album.trim().equals(albumName, ignoreCase = true) &&
                (!isGeneric || t.artist.trim().equals(artistName, ignoreCase = true))
        }.sortedWith(
            compareBy<AudioTrackItem>(
                { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                { it.title.lowercase(Locale.US) }
            )
        )
        val queue = albumTracks.ifEmpty { listOf(track) }
        val startIndex = queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        app.playerRepository.playQueue(queue, startIndex)
    }

    private suspend fun playMoreByArtistFromLibrary(app: RovaDapApp, track: AudioTrackItem) {
        val all = loadLibrary(app)
        val artist = track.artist.trim()
        val artistTracks = all.filter { it.artist.trim().equals(artist, ignoreCase = true) }
            .sortedWith(
                compareBy<AudioTrackItem>(
                    { it.album.lowercase(Locale.US) },
                    { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                    { it.title.lowercase(Locale.US) }
                )
            )
        val queue = artistTracks.ifEmpty { listOf(track) }
        val startIndex = queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        app.playerRepository.playQueue(queue, startIndex)
    }

    private suspend fun loadLibrary(app: RovaDapApp): List<AudioTrackItem> =
        app.loadAllLibraryTracks()

    private fun setAsRingtone(context: Context, track: AudioTrackItem) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(context)) {
            Toast.makeText(
                context,
                "Izinkan \"Ubah pengaturan sistem\" untuk menjadikan nada dering",
                Toast.LENGTH_LONG
            ).show()
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (_: Throwable) {
            }
            return
        }
        try {
            val uri = resolveRingtoneUri(context, track)
            RingtoneManager.setActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE, uri)
            Toast.makeText(context, "Nada dering diset: ${cleanTitle(track)}", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(context, "Gagal menjadikan nada dering", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveRingtoneUri(context: Context, track: AudioTrackItem): Uri {
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID),
                "${MediaStore.Audio.Media.DATA} = ?",
                arrayOf(track.filePath),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                }
            }
        } catch (_: Throwable) {
        }
        val file = File(track.filePath)
        return if (file.canRead()) Uri.fromFile(file) else Uri.parse(track.uriString)
    }

    private fun confirmDeleteTrack(
        context: Context,
        app: RovaDapApp,
        track: AudioTrackItem,
        onDeleted: (() -> Unit)?
    ) {
        AlertDialog.Builder(context)
            .setTitle("Hapus lagu?")
            .setMessage("\"${cleanTitle(track)}\" akan dihapus permanen dari perangkat.")
            .setPositiveButton("Hapus") { _, _ ->
                val deleted = TrackFileManager.deleteTrack(app, track)
                if (deleted) {
                    Toast.makeText(context, "Lagu dihapus", Toast.LENGTH_SHORT).show()
                    onDeleted?.invoke()
                } else {
                    Toast.makeText(context, "Gagal menghapus file", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private const val MENU_PLAY = 1
    private const val MENU_PLAY_NEXT = 2
    private const val MENU_PLAY_ALBUM = 3
    private const val MENU_ADD_QUEUE = 4
    private const val MENU_ADD_PLAYLIST = 5
    private const val MENU_MORE_ARTIST = 6
    private const val MENU_RINGTONE = 7
    private const val MENU_REMOVE_PLAYLIST = 8
    private const val MENU_DELETE = 9
}
