package id.rovadap.core.scanner

import id.rovadap.core.model.AudioTrackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlaylistAndSearchTest {

    private fun sampleTrack(id: Long, title: String, artist: String, album: String, folder: String): AudioTrackItem {
        return AudioTrackItem(
            id = id,
            title = title,
            artist = artist,
            album = album,
            trackNumber = id.toInt(),
            uriString = "file://$folder/$title.flac",
            filePath = "$folder/$title.flac",
            folderPath = folder,
            fileName = "$title.flac",
            durationMs = 210_000L,
            format = "FLAC",
            sampleRateHz = 96000,
            bitDepth = 24,
            bitrateKbps = 2800,
            channels = 2
        )
    }

    @Test
    fun playlistRepository_crudAndJsonPersistenceRoundTrip() {
        val tempFile = File.createTempFile("playlists_test", ".json").apply { delete() }
        tempFile.deleteOnExit()

        val repo = PlaylistRepository(tempFile)
        val t1 = sampleTrack(1L, "Plastic Faith", "510", "Single", "/sdcard/Music/MOSHING")
        val t2 = sampleTrack(2L, "Anti-pattern", "After the Burial", "Wolves Within", "/sdcard/Music/MOSHING")

        val pl = repo.createPlaylist("IEM Metal", listOf(t1))
        assertEquals("IEM Metal", pl.name)
        assertEquals(1, repo.getPlaylist(pl.id)!!.tracks.size)

        // Duplicate ignored, t2 added
        assertEquals(false, repo.addTrackToPlaylist(pl.id, t1))
        assertEquals(true, repo.addTrackToPlaylist(pl.id, t2))
        assertEquals(2, repo.getPlaylist(pl.id)!!.tracks.size)

        repo.renamePlaylist(pl.id, "Moshing Lossless")
        assertEquals("Moshing Lossless", repo.getPlaylist(pl.id)!!.name)

        // Reload from disk via a fresh repository instance
        val reloaded = PlaylistRepository(tempFile)
        val loadedPl = reloaded.getPlaylist(pl.id)!!
        assertEquals("Moshing Lossless", loadedPl.name)
        assertEquals(2, loadedPl.tracks.size)
        assertEquals(96000, loadedPl.tracks[0].sampleRateHz)

        reloaded.removeTrackFromPlaylist(pl.id, 0)
        assertEquals(1, reloaded.getPlaylist(pl.id)!!.tracks.size)
        assertEquals("Anti-pattern", reloaded.getPlaylist(pl.id)!!.tracks[0].title)

        reloaded.deletePlaylist(pl.id)
        assertTrue(reloaded.playlists.value.isEmpty())
    }

    @Test
    fun trackSearchEngine_matchesTitleArtistAlbumFileNameAndFolder() {
        val t1 = sampleTrack(1L, "Plastic Faith", "510", "Plastic Faith - Single", "/sdcard/Music/MOSHING")
        val t2 = sampleTrack(2L, "Hotel California", "Eagles", "Live 1994", "/sdcard/Music/Classic")
        val all = listOf(t1, t2)

        assertEquals(listOf(t1), TrackSearchEngine.filterTracks(all, "plastic 510"))
        assertEquals(listOf(t2), TrackSearchEngine.filterTracks(all, "eagles"))
        assertEquals(listOf(t1), TrackSearchEngine.filterTracks(all, "moshing"))
        assertEquals(all, TrackSearchEngine.filterTracks(all, "   "))
    }
}
