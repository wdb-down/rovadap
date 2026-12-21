package id.rovadap.core.audio.controller

import id.rovadap.core.model.AudioTrackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioQueuePlannerTest {

    private fun track(id: Long, uri: String): AudioTrackItem = AudioTrackItem(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        trackNumber = 1,
        uriString = uri,
        filePath = "",
        folderPath = "",
        fileName = "",
        durationMs = 1000L,
        format = "OPUS",
        sampleRateHz = 48000,
        bitDepth = 16,
        bitrateKbps = 128,
        channels = 2
    )

    @Test
    fun planAppend_keepsActiveQueuePrefixAndAppendsOnlyNewTracksAtTail() {
        val active = track(1, "rovadap-ytm://seedA")
        val next = track(2, "rovadap-ytm://trackB")
        val existing = listOf(active, next)
        val fetched = listOf(
            track(3, "rovadap-ytm://seedA"), // duplicate of active seed
            track(4, "rovadap-ytm://trackB"), // duplicate of queue item
            track(5, "rovadap-ytm://trackC"),
            track(6, "rovadap-ytm://trackD")
        )

        val accepted = RadioQueuePlanner.planAppend(existing, fetched, maxOnlineQueue = 100)

        assertEquals(listOf(5L, 6L), accepted.map { it.id })
        // Existing prefix is untouched, so the currently playing item never changes.
        assertEquals(existing, listOf(active, next))
        assertEquals(1L, existing[0].id)
    }

    @Test
    fun planAppend_respectsOnlineQueueCapacity() {
        val existing = listOf(
            track(1, "rovadap-ytm://a"),
            track(2, "rovadap-ytm://b")
        )
        val fetched = listOf(
            track(3, "rovadap-ytm://c"),
            track(4, "rovadap-ytm://d"),
            track(5, "rovadap-ytm://e")
        )

        val accepted = RadioQueuePlanner.planAppend(existing, fetched, maxOnlineQueue = 4)

        assertEquals(listOf(3L, 4L), accepted.map { it.id })
    }

    @Test
    fun planAppend_ignoresLocalAndNonYtmItems() {
        val existing = listOf(track(1, "rovadap-ytm://a"))
        val fetched = listOf(
            track(2, "file:///storage/music/local.flac"),
            track(3, "https://example.com/stream"),
            track(4, "rovadap-ytm://b")
        )

        val accepted = RadioQueuePlanner.planAppend(existing, fetched, maxOnlineQueue = 100)

        assertEquals(listOf(4L), accepted.map { it.id })
        assertNull(RadioQueuePlanner.onlineVideoId("file:///storage/music/local.flac"))
    }
}
