package id.rovadap.core.audio.pipeline

import id.rovadap.core.model.CrossfeedLevel
import id.rovadap.core.model.DspConfig
import id.rovadap.core.model.DspDefaults
import id.rovadap.core.model.EqBandConfig
import id.rovadap.core.model.EqPreset
import id.rovadap.core.model.ReplayGainMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure org.json codec shared by DspPresetRepository and unit tests.
 */
internal object DspJsonCodec {

    fun serializeConfigJson(config: DspConfig): String {
        val obj = JSONObject().apply {
            put("presetName", config.presetName)
            put("bypass", config.bypass)
            put("preampDb", config.preampDb.toDouble())
            put("autoPreamp", config.autoPreamp)
            put("limiterEnabled", config.limiterEnabled)
            put("replayGainMode", config.replayGainMode.name)
            put("replayGainFallbackDb", config.replayGainFallbackDb.toDouble())
            put("stereoBalance", config.stereoBalance.toDouble())
            put("crossfeedLevel", config.crossfeedLevel.name)

            val bandsArr = JSONArray()
            config.bands.forEach { band ->
                bandsArr.put(
                    JSONObject().apply {
                        put("index", band.index)
                        put("frequencyHz", band.frequencyHz)
                        put("gainDb", band.gainDb.toDouble())
                        put("q", band.q.toDouble())
                        put("filterType", band.filterType.name)
                        put("enabled", band.enabled)
                    }
                )
            }
            put("bands", bandsArr)
        }
        return obj.toString()
    }

    fun parseConfigJson(raw: String): DspConfig? {
        return try {
            val obj = JSONObject(raw)
            val bandsArr = obj.optJSONArray("bands")
            val defaultBands = DspDefaults.defaultBands()
            val bands = if (bandsArr != null && bandsArr.length() == defaultBands.size) {
                List(bandsArr.length()) { i ->
                    val b = bandsArr.getJSONObject(i)
                    EqBandConfig(
                        index = b.optInt("index", i),
                        frequencyHz = b.optDouble("frequencyHz", defaultBands[i].frequencyHz),
                        gainDb = b.optDouble("gainDb", 0.0).toFloat(),
                        q = b.optDouble("q", defaultBands[i].q.toDouble()).toFloat(),
                        filterType = enumValueOrDefault(
                            b.optString("filterType"),
                            defaultBands[i].filterType
                        ),
                        enabled = b.optBoolean("enabled", true)
                    )
                }
            } else {
                defaultBands
            }

            DspConfig(
                presetName = obj.optString("presetName", "Flat"),
                bypass = obj.optBoolean("bypass", false),
                preampDb = obj.optDouble("preampDb", 0.0).toFloat(),
                autoPreamp = obj.optBoolean("autoPreamp", true),
                limiterEnabled = obj.optBoolean("limiterEnabled", true),
                replayGainMode = enumValueOrDefault(
                    obj.optString("replayGainMode"),
                    ReplayGainMode.TRACK
                ),
                replayGainFallbackDb = obj.optDouble("replayGainFallbackDb", 0.0).toFloat(),
                stereoBalance = obj.optDouble("stereoBalance", 0.0).toFloat(),
                crossfeedLevel = enumValueOrDefault(
                    obj.optString("crossfeedLevel"),
                    CrossfeedLevel.OFF
                ),
                bands = bands
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun serializePresetListJson(presets: List<EqPreset>): String {
        val arr = JSONArray()
        presets.forEach { preset ->
            arr.put(
                JSONObject().apply {
                    put("name", preset.name)
                    put("config", JSONObject(serializeConfigJson(preset.config)))
                }
            )
        }
        return arr.toString()
    }

    fun parsePresetListJson(raw: String): List<EqPreset> {
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val cfgObj = item.optJSONObject("config") ?: continue
                    val cfg = parseConfigJson(cfgObj.toString()) ?: continue
                    add(EqPreset(name = name, isBuiltIn = false, config = cfg))
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private inline fun <reified T : Enum<T>> enumValueOrDefault(name: String, fallback: T): T {
        return try {
            enumValueOf<T>(name)
        } catch (_: Throwable) {
            fallback
        }
    }
}
