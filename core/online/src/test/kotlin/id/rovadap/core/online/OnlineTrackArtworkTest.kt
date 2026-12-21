package id.rovadap.core.online

import id.rovadap.core.model.AudioTrackItem
import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineTrackArtworkTest {
    @Test
    fun toAudioTrackItemStoresArtworkUri() {
        val track = OnlineTrack(
            videoId = "abc",
            title = "T",
            artist = "A",
            thumbnailUrl = "https://lh3.googleusercontent.com/x=w120-h120"
        )
        val item = track.toAudioTrackItem()
        assertEquals("https://lh3.googleusercontent.com/x=w544-h544", item.artworkUri)
    }
}