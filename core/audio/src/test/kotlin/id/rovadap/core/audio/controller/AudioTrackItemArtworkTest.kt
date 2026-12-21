package id.rovadap.core.audio.controller

import id.rovadap.core.model.AudioTrackItem
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTrackItemArtworkTest {
    @Test
    fun artworkUriPreservedByCopy() {
        val track = AudioTrackItem(
            id = 1L,
            title = "T",
            artist = "A",
            album = "Album",
            trackNumber = 1,
            uriString = "rovadap-ytm://abc",
            filePath = "",
            folderPath = "",
            fileName = "",
            durationMs = 1000L,
            format = "OPUS",
            sampleRateHz = 48000,
            bitDepth = 16,
            bitrateKbps = 128,
            channels = 2,
            artworkUri = "https://example.com/art.jpg"
        )
        val copied = track.copy(sampleRateHz = 96000)
        assertEquals("https://example.com/art.jpg", copied.artworkUri)
    }
}
