package id.rovadap.core.scanner

import id.rovadap.core.model.AudioPlaylist
import id.rovadap.core.model.AudioTrackItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight org.json serializer/deserializer for user playlists stored in filesDir/playlists.json.
 */
object PlaylistJsonCodec {

    fun serializePlaylists(playlists: List<AudioPlaylist>): String {
        val arr = JSONArray()
        playlists.forEach { playlist ->
            val tracksArr = JSONArray()
            playlist.tracks.forEach { tracksArr.put(serializeTrack(it)) }
            arr.put(
                JSONObject().apply {
                    put("id", playlist.id)
                    put("name", playlist.name)
                    put("updatedAtMs", playlist.updatedAtMs)
                    put("tracks", tracksArr)
                }
            )
        }
        return arr.toString()
    }

    fun parsePlaylists(raw: String): List<AudioPlaylist> {
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val updatedAtMs = obj.optLong("updatedAtMs", 0L)
                    val tracksArr = obj.optJSONArray("tracks") ?: JSONArray()
                    val tracks = buildList {
                        for (t in 0 until tracksArr.length()) {
                            val trackObj = tracksArr.optJSONObject(t) ?: continue
                            parseTrack(trackObj)?.let(::add)
                        }
                    }
                    add(AudioPlaylist(id = id, name = name, tracks = tracks, updatedAtMs = updatedAtMs))
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun serializeTrack(t: AudioTrackItem): JSONObject {
        return JSONObject().apply {
            put("id", t.id)
            put("title", t.title)
            put("artist", t.artist)
            put("album", t.album)
            put("trackNumber", t.trackNumber)
            put("uriString", t.uriString)
            put("filePath", t.filePath)
            put("folderPath", t.folderPath)
            put("fileName", t.fileName)
            put("durationMs", t.durationMs)
            put("format", t.format)
            put("sampleRateHz", t.sampleRateHz)
            put("bitDepth", t.bitDepth)
            put("bitrateKbps", t.bitrateKbps)
            put("channels", t.channels)
            put("cueStartMs", t.cueStartMs)
            put("cueEndMs", t.cueEndMs)
            if (t.artworkUri.isNotBlank()) put("artworkUri", t.artworkUri)
            t.replayGainTrackDb?.let { put("replayGainTrackDb", it.toDouble()) }
            t.replayGainAlbumDb?.let { put("replayGainAlbumDb", it.toDouble()) }
            t.replayGainTrackPeak?.let { put("replayGainTrackPeak", it.toDouble()) }
            t.replayGainAlbumPeak?.let { put("replayGainAlbumPeak", it.toDouble()) }
        }
    }

    private fun parseTrack(obj: JSONObject): AudioTrackItem? {
        val filePath = obj.optString("filePath")
        val uriString = obj.optString("uriString").takeIf { it.isNotBlank() } ?: return null
        return AudioTrackItem(
            id = obj.optLong("id", 0L),
            title = obj.optString("title", "Unknown Track"),
            artist = obj.optString("artist", "Unknown Artist"),
            album = obj.optString("album", "Unknown Album"),
            trackNumber = obj.optInt("trackNumber", 0),
            uriString = uriString,
            filePath = filePath,
            folderPath = obj.optString("folderPath"),
            fileName = obj.optString("fileName"),
            durationMs = obj.optLong("durationMs", 0L),
            format = obj.optString("format", "--"),
            sampleRateHz = obj.optInt("sampleRateHz", 0),
            bitDepth = obj.optInt("bitDepth", 0),
            bitrateKbps = obj.optInt("bitrateKbps", 0),
            channels = obj.optInt("channels", 2),
            cueStartMs = obj.optLong("cueStartMs", 0L),
            cueEndMs = obj.optLong("cueEndMs", -1L),
            artworkUri = obj.optString("artworkUri", ""),
            replayGainTrackDb = if (obj.has("replayGainTrackDb")) obj.getDouble("replayGainTrackDb").toFloat() else null,
            replayGainAlbumDb = if (obj.has("replayGainAlbumDb")) obj.getDouble("replayGainAlbumDb").toFloat() else null,
            replayGainTrackPeak = if (obj.has("replayGainTrackPeak")) obj.getDouble("replayGainTrackPeak").toFloat() else null,
            replayGainAlbumPeak = if (obj.has("replayGainAlbumPeak")) obj.getDouble("replayGainAlbumPeak").toFloat() else null
        )
    }
}
