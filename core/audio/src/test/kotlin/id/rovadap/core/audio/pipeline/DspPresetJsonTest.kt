package id.rovadap.core.audio.pipeline

import id.rovadap.core.model.CrossfeedLevel
import id.rovadap.core.model.DspConfig
import id.rovadap.core.model.DspDefaults
import id.rovadap.core.model.EqBandConfig
import id.rovadap.core.model.EqFilterType
import id.rovadap.core.model.EqPreset
import id.rovadap.core.model.ReplayGainMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Verifies production DspJsonCodec round-trip serialization for DspConfig & EqPreset lists.
 */
class DspPresetJsonTest {

    @Test
    fun dspConfigAndPresetList_roundTripJsonPreservesAllFields() {
        val bands = DspDefaults.defaultBands().toMutableList()
        bands[0] = EqBandConfig(0, 35.0, 4.5f, 0.8f, EqFilterType.LOW_SHELF, enabled = true)
        bands[5] = EqBandConfig(5, 1200.0, -3.0f, 2.2f, EqFilterType.PEAKING, enabled = false)

        val original = DspConfig(
            presetName = "My IEM Curve",
            bypass = false,
            preampDb = -2.5f,
            autoPreamp = true,
            limiterEnabled = true,
            replayGainMode = ReplayGainMode.ALBUM,
            replayGainFallbackDb = -3.5f,
            stereoBalance = -0.15f,
            crossfeedLevel = CrossfeedLevel.MEDIUM,
            bands = bands
        )

        val configJson = DspJsonCodec.serializeConfigJson(original)
        val parsed = DspJsonCodec.parseConfigJson(configJson)
        assertNotNull(parsed)
        assertEquals(original.presetName, parsed!!.presetName)
        assertEquals(original.preampDb, parsed.preampDb, 0.001f)
        assertEquals(original.replayGainMode, parsed.replayGainMode)
        assertEquals(original.replayGainFallbackDb, parsed.replayGainFallbackDb, 0.001f)
        assertEquals(original.stereoBalance, parsed.stereoBalance, 0.001f)
        assertEquals(original.crossfeedLevel, parsed.crossfeedLevel)
        assertEquals(35.0, parsed.bands[0].frequencyHz, 0.01)
        assertEquals(4.5f, parsed.bands[0].gainDb, 0.01f)
        assertEquals(false, parsed.bands[5].enabled)
        assertEquals(2.2f, parsed.bands[5].q, 0.01f)

        val listJson = DspJsonCodec.serializePresetListJson(
            listOf(EqPreset(name = "My IEM Curve", isBuiltIn = false, config = original))
        )
        val parsedList = DspJsonCodec.parsePresetListJson(listJson)
        assertEquals(1, parsedList.size)
        assertEquals("My IEM Curve", parsedList[0].name)
        assertEquals(CrossfeedLevel.MEDIUM, parsedList[0].config.crossfeedLevel)
    }
}
