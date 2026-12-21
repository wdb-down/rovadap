package id.rovadap.core.online

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class OnlineArtworkTest {

    @Test
    fun normalizeArtworkUrl_upgradesSmallLh3Urls() {
        assertEquals(
            "https://lh3.googleusercontent.com/x=w544-h544",
            normalizeArtworkUrl("https://lh3.googleusercontent.com/x=w120-h120")
        )
        assertEquals(
            "https://lh3.googleusercontent.com/a/b/w544-h544-c",
            normalizeArtworkUrl("https://lh3.googleusercontent.com/a/b/w60-h60-c")
        )
    }

    @Test
    fun normalizeArtworkUrl_keepsLargeAndOtherHosts() {
        assertEquals(
            "https://lh3.googleusercontent.com/x=w1080-h1080",
            normalizeArtworkUrl("https://lh3.googleusercontent.com/x=w1080-h1080")
        )
        assertEquals(
            "https://i.ytimg.com/vi/abc/hqdefault.jpg",
            normalizeArtworkUrl("https://i.ytimg.com/vi/abc/hqdefault.jpg")
        )
        assertEquals(
            "https://example.com/img.png?w=100&h=100",
            normalizeArtworkUrl("https://example.com/img.png?w=100&h=100")
        )
    }

    @Test
    fun radioTrackKeepsThumbnail() {
        // Smoke: normalization alias works on OnlineTrack
        val t = OnlineTrack("v", "T", "A", thumbnailUrl = "https://lh3.googleusercontent.com/x=w96-h96")
        assertEquals("https://lh3.googleusercontent.com/x=w544-h544", t.normalizedThumbnailUrl())
    }
}