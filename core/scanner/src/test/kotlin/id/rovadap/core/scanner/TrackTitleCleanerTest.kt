package id.rovadap.core.scanner

import org.junit.Assert.assertEquals
import org.junit.Test

class TrackTitleCleanerTest {

    @Test
    fun stripsLeadingTrackNumberAndExtension() {
        assertEquals("Plastic Faith", TrackTitleCleaner.clean("01 - Plastic Faith.flac", "01 - Plastic Faith.flac", "510"))
        assertEquals("Alive", TrackTitleCleaner.clean("2. Alive", "2. Alive.opus", "Unknown Artist"))
        assertEquals("Callout", TrackTitleCleaner.clean("Track 03 - Callout", "Track 03 - Callout.mp3", "510"))
    }

    @Test
    fun replacesUnderscoresAndDuplicatedArtistPrefix() {
        assertEquals("Dead Clowd", TrackTitleCleaner.clean("510 - Dead_Clowd", "510 - Dead Clowd.opus", "510"))
        assertEquals("Wolves Within", TrackTitleCleaner.clean("Wolves_Within", "Wolves_Within.flac", "After the Burial"))
    }

    @Test
    fun keepsNumericTitlesUntouchedAndFallsBackToFileName() {
        assertEquals("510 - Alive", TrackTitleCleaner.clean("510 - Alive", "510 - Alive.opus", "Unknown Artist"))
        assertEquals("24K Magic", TrackTitleCleaner.clean("24K Magic", "24K Magic.mp3", "Bruno Mars"))
        assertEquals("Mama", TrackTitleCleaner.clean("   ", "Mama.opus", "510"))
    }
}
