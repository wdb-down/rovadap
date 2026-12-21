package id.rovadap.player.ui.browser

import id.rovadap.core.model.AudioTrackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueArtworkResolverTest {

    @Test
    fun resolveOnlineArtworkUrl_preservesHttpAndHttpsForQueueItems() {
        val online = AudioTrackItem(
            id = 42L,
            title = "Online Song",
            artist = "Artist",
            album = "YouTube Music",
            trackNumber = 0,
            uriString = "rovadap-ytm://abc123",
            filePath = "",
            folderPath = "",
            fileName = "",
            durationMs = 180_000L,
            format = "OPUS",
            sampleRateHz = 48000,
            bitDepth = 0,
            bitrateKbps = 160,
            channels = 2,
            artworkUri = "  https://lh3.googleusercontent.com/cover=w226-h226  "
        )
        val row = BrowserRow.TrackRow(online, 0)

        assertEquals(
            "https://lh3.googleusercontent.com/cover=w226-h226",
            resolveOnlineArtworkUrl(row.track.artworkUri)
        )
        assertEquals(
            "http://example.com/thumb.jpg",
            resolveOnlineArtworkUrl("http://example.com/thumb.jpg")
        )
    }

    @Test
    fun resolveOnlineArtworkUrl_returnsNullForLocalOrBlankArtwork() {
        assertNull(resolveOnlineArtworkUrl(""))
        assertNull(resolveOnlineArtworkUrl("   "))
        assertNull(resolveOnlineArtworkUrl("/storage/emulated/0/Music/cover.jpg"))
    }
}
