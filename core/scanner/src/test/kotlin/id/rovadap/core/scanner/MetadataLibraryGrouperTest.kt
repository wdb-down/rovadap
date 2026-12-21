package id.rovadap.core.scanner

import id.rovadap.core.model.AudioTrackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataLibraryGrouperTest {

    private fun track(
        id: Long,
        title: String,
        artist: String,
        album: String,
        trackNum: Int = 1
    ) = AudioTrackItem(
        id = id,
        title = title,
        artist = artist,
        album = album,
        trackNumber = trackNum,
        uriString = "file:///sdcard/Music/$id.opus",
        filePath = "/sdcard/Music/$id.opus",
        folderPath = "/sdcard/Music",
        fileName = "$id.opus",
        durationMs = 200_000L,
        format = "OPUS",
        sampleRateHz = 48000,
        bitDepth = 0,
        bitrateKbps = 144,
        channels = 2
    )

    @Test
    fun groupsAlbumsSinglesAndArtistsAccurately() {
        val tracks = listOf(
            track(1L, "Track B", "After the Burial", "Wolves Within", trackNum = 2),
            track(2L, "Track A", "After the Burial", "Wolves Within", trackNum = 1),
            track(3L, "Hum From The Hollow", "After the Burial", "Hum From The Hollow - Single", trackNum = 1),
            track(4L, "Plastic Faith", "510", "Plastic Faith - Single", trackNum = 1),
            track(5L, "B-Side", "510", "Plastic Faith - Single", trackNum = 2),
            track(6L, "Loose Song 1", "Artist X", "Unknown Album", trackNum = 0),
            track(7L, "Loose Song 2", "Artist Y", "Unknown Album", trackNum = 0)
        )

        val grouped = MetadataLibraryGrouper.groupAll(tracks)

        // Albums: only "Wolves Within" (>= 2 tracks, not tagged Single)
        assertEquals(1, grouped.albums.size)
        assertEquals("Wolves Within", grouped.albums[0].albumName)
        assertEquals(listOf("Track A", "Track B"), grouped.albums[0].tracks.map { it.title })

        // Singles: "Hum From The Hollow - Single" (1 track), "Plastic Faith - Single" (2 tracks tagged Single),
        // and the 2 separate Unknown Album singles for Artist X and Artist Y
        assertEquals(4, grouped.singles.size)
        assertTrue(grouped.singles.any { it.albumName == "Plastic Faith - Single" && it.tracks.size == 2 })
        assertTrue(grouped.singles.any { it.albumName == "Hum From The Hollow - Single" && it.tracks.size == 1 })

        // Artists: 510 (0 albums, 1 single), After the Burial (1 album, 1 single), Artist X, Artist Y
        assertEquals(4, grouped.artists.size)
        val atb = grouped.artists.first { it.artistName == "After the Burial" }
        assertEquals(1, atb.albumCount)
        assertEquals(1, atb.singleCount)
        assertEquals(3, atb.tracks.size)
    }
}
