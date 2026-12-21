package id.rovadap.player.ui.playlist

import android.content.Context
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import id.rovadap.core.model.AudioPlaylist
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.scanner.PlaylistRepository

object PlaylistDialogHelper {

    fun showCreatePlaylistDialog(
        context: Context,
        playlistRepository: PlaylistRepository,
        initialTracks: List<AudioTrackItem> = emptyList(),
        onCreated: ((AudioPlaylist) -> Unit)? = null
    ) {
        val input = EditText(context).apply {
            hint = "Playlist name (e.g. Late Night IEM)"
        }
        AlertDialog.Builder(context)
            .setTitle("New Playlist")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val created = playlistRepository.createPlaylist(input.text.toString(), initialTracks)
                Toast.makeText(
                    context,
                    "Created \"${created.name}\" (${created.tracks.size} tracks)",
                    Toast.LENGTH_SHORT
                ).show()
                onCreated?.invoke(created)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showRenamePlaylistDialog(
        context: Context,
        playlistRepository: PlaylistRepository,
        playlist: AudioPlaylist,
        onRenamed: (() -> Unit)? = null
    ) {
        val input = EditText(context).apply {
            setText(playlist.name)
            setSelection(playlist.name.length)
        }
        AlertDialog.Builder(context)
            .setTitle("Rename Playlist")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                playlistRepository.renamePlaylist(playlist.id, input.text.toString())
                onRenamed?.invoke()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showAddTracksToPlaylistDialog(
        context: Context,
        playlistRepository: PlaylistRepository,
        tracks: List<AudioTrackItem>
    ) {
        if (tracks.isEmpty()) return
        val existing = playlistRepository.playlists.value
        val labels = existing.map { "${it.name} (${it.tracks.size} tracks)" }.toTypedArray() +
            "+ Create New Playlist…"

        AlertDialog.Builder(context)
            .setTitle(if (tracks.size == 1) "Add Track to Playlist" else "Add ${tracks.size} Tracks to Playlist")
            .setItems(labels) { _, which ->
                if (which == existing.size) {
                    showCreatePlaylistDialog(context, playlistRepository, tracks)
                } else {
                    val target = existing[which]
                    val added = playlistRepository.addTracksToPlaylist(target.id, tracks)
                    Toast.makeText(
                        context,
                        if (added > 0) "Added $added track(s) to \"${target.name}\"" else "Already in \"${target.name}\"",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
