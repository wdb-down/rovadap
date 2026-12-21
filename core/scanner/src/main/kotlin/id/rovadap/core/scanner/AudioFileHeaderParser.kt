package id.rovadap.core.scanner

import android.media.MediaMetadataRetriever
import android.net.Uri
import id.rovadap.core.model.AudioTrackItem
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

internal data class AudioTechnicalMetadata(
    val format: String,
    val sampleRateHz: Int,
    val bitDepth: Int,
    val bitrateKbps: Int,
    val channels: Int,
    val durationMs: Long
)

internal data class ReplayGainTags(
    val trackGainDb: Float? = null,
    val albumGainDb: Float? = null,
    val trackPeak: Float? = null,
    val albumPeak: Float? = null
)

internal data class ParsedTags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val trackNumber: Int,
    val durationMs: Long,
    val bitrateKbps: Int,
    val sampleRateHz: Int,
    val bitDepth: Int
)

/**
 * Lightweight audio header, metadata, and ReplayGain tag reader.
 * Never loads full audio files into RAM.
 */
object AudioFileHeaderParser {

    val SUPPORTED_EXTENSIONS = setOf("flac", "wav", "alac", "m4a", "ogg", "opus", "mp3")

    fun isSupportedAudioFile(file: File): Boolean {
        if (!file.isFile) return false
        return file.extension.lowercase(Locale.US) in SUPPORTED_EXTENSIONS
    }

    fun parseTrack(file: File): AudioTrackItem {
        return parseTrackFast(file, mediaStoreRow = null, includeReplayGain = true)
    }

    internal fun parseTrackFast(
        file: File,
        mediaStoreRow: MediaStoreTrackRow?,
        includeReplayGain: Boolean = false
    ): AudioTrackItem {
        val ext = file.extension.lowercase(Locale.US)
        val headerMeta = parseBinaryHeader(file, ext)
        val retrieverTags = if (mediaStoreRow != null) {
            ParsedTags(
                title = mediaStoreRow.title,
                artist = mediaStoreRow.artist?.takeIf { it != "<unknown>" },
                album = mediaStoreRow.album,
                trackNumber = mediaStoreRow.trackNumber,
                durationMs = mediaStoreRow.durationMs,
                bitrateKbps = mediaStoreRow.bitrateBps / 1000,
                sampleRateHz = 0,
                bitDepth = 0
            )
        } else {
            readMediaMetadata(file)
        }
        val replayGain = if (includeReplayGain) parseReplayGainTags(file, ext) else ReplayGainTags()

        val format = resolveFormatLabel(ext, headerMeta, retrieverTags)
        val sampleRate = when {
            headerMeta != null && headerMeta.sampleRateHz > 0 -> headerMeta.sampleRateHz
            retrieverTags.sampleRateHz > 0 -> retrieverTags.sampleRateHz
            else -> 0
        }
        val bitDepth = when {
            headerMeta != null && headerMeta.bitDepth > 0 -> headerMeta.bitDepth
            retrieverTags.bitDepth > 0 -> retrieverTags.bitDepth
            else -> 0
        }
        val durationMs = when {
            retrieverTags.durationMs > 0L -> retrieverTags.durationMs
            headerMeta != null && headerMeta.durationMs > 0L -> headerMeta.durationMs
            else -> 0L
        }
        val bitrateKbps = when {
            retrieverTags.bitrateKbps > 0 -> retrieverTags.bitrateKbps
            headerMeta != null && headerMeta.bitrateKbps > 0 -> headerMeta.bitrateKbps
            durationMs > 0L -> ((file.length() * 8L) / durationMs).toInt()
            else -> 0
        }
        val channels = headerMeta?.channels?.takeIf { it > 0 } ?: 2

        val artist = retrieverTags.artist?.takeIf { it.isNotBlank() }
            ?: "Unknown Artist"
        val title = TrackTitleCleaner.clean(
            rawTitle = retrieverTags.title?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension,
            fileName = file.name,
            artist = artist
        )
        val album = retrieverTags.album?.takeIf { it.isNotBlank() }
            ?: (file.parentFile?.name ?: "Unknown Album")

        return AudioTrackItem(
            id = stableTrackId(file.absolutePath, 0),
            title = title,
            artist = artist,
            album = album,
            trackNumber = retrieverTags.trackNumber,
            uriString = if (file.canRead()) Uri.fromFile(file).toString() else (mediaStoreRow?.contentUri ?: Uri.fromFile(file).toString()),
            filePath = file.absolutePath,
            folderPath = file.parentFile?.absolutePath.orEmpty(),
            fileName = file.name,
            durationMs = durationMs,
            format = format,
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
            bitrateKbps = bitrateKbps,
            channels = channels,
            replayGainTrackDb = replayGain.trackGainDb,
            replayGainAlbumDb = replayGain.albumGainDb,
            replayGainTrackPeak = replayGain.trackPeak,
            replayGainAlbumPeak = replayGain.albumPeak
        )
    }

    /**
     * Reads ReplayGain & MediaMetadataRetriever details on demand for the currently playing track.
     */
    fun enrichTrackForPlayback(track: AudioTrackItem): AudioTrackItem {
        val file = File(track.filePath)
        if (!file.isFile || !file.canRead()) return track
        val ext = file.extension.lowercase(Locale.US)
        val rg = parseReplayGainTags(file, ext)
        val needTech = track.sampleRateHz <= 0 || track.bitrateKbps <= 0
        val extra = if (needTech) readMediaMetadata(file) else null

        return track.copy(
            artworkUri = track.artworkUri,
            sampleRateHz = track.sampleRateHz.takeIf { it > 0 } ?: (extra?.sampleRateHz ?: 0),
            bitDepth = track.bitDepth.takeIf { it > 0 } ?: (extra?.bitDepth ?: 0),
            bitrateKbps = track.bitrateKbps.takeIf { it > 0 } ?: (extra?.bitrateKbps ?: 0),
            replayGainTrackDb = rg.trackGainDb ?: track.replayGainTrackDb,
            replayGainAlbumDb = rg.albumGainDb ?: track.replayGainAlbumDb,
            replayGainTrackPeak = rg.trackPeak ?: track.replayGainTrackPeak,
            replayGainAlbumPeak = rg.albumPeak ?: track.replayGainAlbumPeak
        )
    }

    private fun resolveFormatLabel(
        ext: String,
        headerMeta: AudioTechnicalMetadata?,
        tags: ParsedTags
    ): String {
        if (headerMeta != null && headerMeta.format.isNotBlank()) {
            return headerMeta.format
        }
        if (ext == "m4a" && tags.bitDepth >= 16) {
            return "ALAC"
        }
        return ext.uppercase(Locale.US)
    }

    private fun readMediaMetadata(file: File): ParsedTags {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
            val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            val trackRaw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
            val trackNumber = trackRaw?.substringBefore('/')?.trim()?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toLongOrNull() ?: 0L
            val sampleRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)
                ?.toIntOrNull() ?: 0
            val bitsPerSample = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)
                ?.toIntOrNull() ?: 0

            ParsedTags(
                title = title,
                artist = artist,
                album = album,
                trackNumber = trackNumber,
                durationMs = durationMs,
                bitrateKbps = (bitrateBps / 1000L).toInt(),
                sampleRateHz = sampleRate,
                bitDepth = bitsPerSample
            )
        } catch (_: Throwable) {
            ParsedTags(null, null, null, 0, 0L, 0, 0, 0)
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun parseReplayGainTags(file: File, ext: String): ReplayGainTags {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val scanSize = minOf(raf.length(), 65536L).toInt()
                if (scanSize <= 0) return ReplayGainTags()
                val buf = ByteArray(scanSize)
                raf.readFully(buf)
                extractReplayGainFromHeaderBytes(buf)
            }
        } catch (_: Throwable) {
            ReplayGainTags()
        }
    }

    /**
     * Scans Vorbis comments (FLAC/OGG/OPUS) and ID3v2 TXXX tags (MP3, including UTF-16)
     * in the first 64 KB for REPLAYGAIN_* tags.
     */
    internal fun extractReplayGainFromHeaderBytes(bytes: ByteArray): ReplayGainTags {
        var trackGain: Float? = null
        var albumGain: Float? = null
        var trackPeak: Float? = null
        var albumPeak: Float? = null

        if (bytes.size >= 10 &&
            bytes[0] == 'I'.code.toByte() &&
            bytes[1] == 'D'.code.toByte() &&
            bytes[2] == '3'.code.toByte()
        ) {
            val majorVersion = bytes[3].toInt() and 0xFF
            val tagSize = ((bytes[6].toInt() and 0x7F) shl 21) or
                ((bytes[7].toInt() and 0x7F) shl 14) or
                ((bytes[8].toInt() and 0x7F) shl 7) or
                (bytes[9].toInt() and 0x7F)
            val limit = minOf(bytes.size, 10 + tagSize)
            var pos = 10

            // Skip optional extended header
            val hasExtendedHeader = (bytes[5].toInt() and 0x40) != 0
            if (hasExtendedHeader && pos + 4 <= limit) {
                val extSize = if (majorVersion >= 4) {
                    ((bytes[pos].toInt() and 0x7F) shl 21) or
                        ((bytes[pos + 1].toInt() and 0x7F) shl 14) or
                        ((bytes[pos + 2].toInt() and 0x7F) shl 7) or
                        (bytes[pos + 3].toInt() and 0x7F)
                } else {
                    4 + (((bytes[pos].toInt() and 0xFF) shl 24) or
                        ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                        ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                        (bytes[pos + 3].toInt() and 0xFF))
                }
                pos += extSize.coerceAtLeast(0)
            }

            while (pos + 10 <= limit) {
                if (bytes[pos] == 0.toByte()) break
                val frameId = String(bytes, pos, 4, Charsets.US_ASCII)
                val frameSize = if (majorVersion >= 4) {
                    ((bytes[pos + 4].toInt() and 0x7F) shl 21) or
                        ((bytes[pos + 5].toInt() and 0x7F) shl 14) or
                        ((bytes[pos + 6].toInt() and 0x7F) shl 7) or
                        (bytes[pos + 7].toInt() and 0x7F)
                } else {
                    ((bytes[pos + 4].toInt() and 0xFF) shl 24) or
                        ((bytes[pos + 5].toInt() and 0xFF) shl 16) or
                        ((bytes[pos + 6].toInt() and 0xFF) shl 8) or
                        (bytes[pos + 7].toInt() and 0xFF)
                }
                pos += 10
                if (frameSize <= 0 || pos + frameSize > limit) break

                if (frameId == "TXXX" && frameSize >= 2) {
                    val decoded = decodeId3Txxx(bytes, pos, frameSize)
                    if (decoded != null) {
                        val (desc, value) = decoded
                        val num = NUMBER_REGEX.find(value)?.value?.toFloatOrNull()
                        if (num != null) {
                            when (desc.uppercase(Locale.US)) {
                                "REPLAYGAIN_TRACK_GAIN" -> trackGain = num
                                "REPLAYGAIN_ALBUM_GAIN" -> albumGain = num
                                "REPLAYGAIN_TRACK_PEAK" -> trackPeak = num
                                "REPLAYGAIN_ALBUM_PEAK" -> albumPeak = num
                            }
                        }
                    }
                }
                pos += frameSize
            }
        }

        val text = String(bytes, Charsets.ISO_8859_1)
        if (trackGain == null) trackGain = findTagFloat(text, "REPLAYGAIN_TRACK_GAIN")
        if (albumGain == null) albumGain = findTagFloat(text, "REPLAYGAIN_ALBUM_GAIN")
        if (trackPeak == null) trackPeak = findTagFloat(text, "REPLAYGAIN_TRACK_PEAK")
        if (albumPeak == null) albumPeak = findTagFloat(text, "REPLAYGAIN_ALBUM_PEAK")
        return ReplayGainTags(trackGain, albumGain, trackPeak, albumPeak)
    }

    private fun decodeId3Txxx(bytes: ByteArray, offset: Int, length: Int): Pair<String, String>? {
        val encoding = bytes[offset].toInt() and 0xFF
        val payloadLen = length - 1
        if (payloadLen <= 0) return null
        val start = offset + 1

        val text = when (encoding) {
            0 -> String(bytes, start, payloadLen, Charsets.ISO_8859_1)
            1 -> String(bytes, start, payloadLen, Charsets.UTF_16)
            2 -> String(bytes, start, payloadLen, Charsets.UTF_16BE)
            3 -> String(bytes, start, payloadLen, Charsets.UTF_8)
            else -> String(bytes, start, payloadLen, Charsets.ISO_8859_1)
        }
        val sepIdx = text.indexOf('\u0000')
        if (sepIdx <= 0) return null
        val desc = text.substring(0, sepIdx).trim()
        val value = text.substring(sepIdx + 1).trim('\u0000', ' ')
        return desc to value
    }

    private fun findTagFloat(haystack: String, key: String): Float? {
        val idx = haystack.indexOf(key, ignoreCase = true)
        if (idx < 0) return null
        val start = idx + key.length
        val end = minOf(haystack.length, start + 32)
        val slice = haystack.substring(start, end)
        // Extract first signed decimal number after '=' or '\0'
        val match = NUMBER_REGEX.find(slice) ?: return null
        return match.value.toFloatOrNull()
    }

    internal fun parseBinaryHeader(file: File, ext: String): AudioTechnicalMetadata? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                when (ext) {
                    "flac" -> parseFlacStreamInfo(raf, file.length())
                    "wav" -> parseWavHeader(raf)
                    "opus", "ogg" -> parseOggHeader(raf, ext)
                    "alac", "m4a" -> parseMp4AlacHeader(raf, ext)
                    else -> null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Parses FLAC magic "fLaC" + METADATA_BLOCK_STREAMINFO (34 bytes).
     */
    internal fun parseFlacStreamInfo(raf: RandomAccessFile, fileSizeBytes: Long): AudioTechnicalMetadata? {
        if (raf.length() < 42) return null
        val header = ByteArray(42)
        raf.readFully(header)
        if (header[0] != 'f'.code.toByte() ||
            header[1] != 'L'.code.toByte() ||
            header[2] != 'a'.code.toByte() ||
            header[3] != 'C'.code.toByte()
        ) {
            return null
        }
        val blockType = header[4].toInt() and 0x7F
        if (blockType != 0) return null

        val b18 = header[18].toInt() and 0xFF
        val b19 = header[19].toInt() and 0xFF
        val b20 = header[20].toInt() and 0xFF
        val b21 = header[21].toInt() and 0xFF
        val b22 = header[22].toInt() and 0xFF
        val b23 = header[23].toInt() and 0xFF
        val b24 = header[24].toInt() and 0xFF
        val b25 = header[25].toInt() and 0xFF

        val sampleRate = (b18 shl 12) or (b19 shl 4) or (b20 ushr 4)
        val channels = ((b20 ushr 1) and 0x07) + 1
        val bitDepth = (((b20 and 0x01) shl 4) or (b21 ushr 4)) + 1

        val totalSamples = ((b21.toLong() and 0x0F) shl 32) or
            (b22.toLong() shl 24) or
            (b23.toLong() shl 16) or
            (b24.toLong() shl 8) or
            b25.toLong()

        val durationMs = if (sampleRate > 0 && totalSamples > 0L) {
            (totalSamples * 1000L) / sampleRate
        } else {
            0L
        }
        val bitrateKbps = if (durationMs > 0L) {
            ((fileSizeBytes * 8L) / durationMs).toInt()
        } else {
            0
        }

        return AudioTechnicalMetadata(
            format = "FLAC",
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
            bitrateKbps = bitrateKbps,
            channels = channels,
            durationMs = durationMs
        )
    }

    /**
     * Parses RIFF/WAVE "fmt " chunk for exact PCM/IEEE-float sample rate and bit depth.
     */
    internal fun parseWavHeader(raf: RandomAccessFile): AudioTechnicalMetadata? {
        if (raf.length() < 44) return null
        val riff = ByteArray(12)
        raf.readFully(riff)
        val riffId = String(riff, 0, 4, Charsets.US_ASCII)
        val waveId = String(riff, 8, 4, Charsets.US_ASCII)
        if (riffId != "RIFF" || waveId != "WAVE") return null

        var channels = 0
        var sampleRate = 0
        var byteRate = 0
        var bitDepth = 0
        var dataSize = 0L

        val chunkHeader = ByteArray(8)
        while (raf.filePointer + 8 <= raf.length()) {
            raf.readFully(chunkHeader)
            val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
            val chunkSize = ByteBuffer.wrap(chunkHeader, 4, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int
                .toLong() and 0xFFFFFFFFL

            if (chunkId == "fmt " && chunkSize >= 16) {
                val fmt = ByteArray(16)
                raf.readFully(fmt)
                val buf = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                buf.short
                channels = buf.short.toInt() and 0xFFFF
                sampleRate = buf.int
                byteRate = buf.int
                buf.short
                bitDepth = buf.short.toInt() and 0xFFFF
                val remaining = chunkSize - 16
                if (remaining > 0) raf.seek(raf.filePointer + remaining)
            } else if (chunkId == "data") {
                dataSize = chunkSize
                break
            } else {
                val skip = chunkSize + (chunkSize and 1L)
                raf.seek((raf.filePointer + skip).coerceAtMost(raf.length()))
            }
        }

        if (sampleRate <= 0) return null
        val durationMs = if (byteRate > 0 && dataSize > 0L) {
            (dataSize * 1000L) / byteRate
        } else {
            0L
        }
        val bitrateKbps = (byteRate * 8) / 1000

        return AudioTechnicalMetadata(
            format = "WAV",
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
            bitrateKbps = bitrateKbps,
            channels = channels,
            durationMs = durationMs
        )
    }

    private fun parseOggHeader(raf: RandomAccessFile, ext: String): AudioTechnicalMetadata? {
        val scanLen = minOf(raf.length(), 128L).toInt()
        if (scanLen < 36) return null
        val buf = ByteArray(scanLen)
        raf.readFully(buf)
        val ascii = String(buf, Charsets.ISO_8859_1)
        val opusIdx = ascii.indexOf("OpusHead")
        if (opusIdx >= 0 && opusIdx + 16 < buf.size) {
            val channels = buf[opusIdx + 9].toInt() and 0xFF
            return AudioTechnicalMetadata(
                format = "OPUS",
                sampleRateHz = 48000,
                bitDepth = 0,
                bitrateKbps = 0,
                channels = channels.coerceAtLeast(1),
                durationMs = 0L
            )
        }
        val vorbisIdx = ascii.indexOf("vorbis")
        if (vorbisIdx >= 0 && vorbisIdx + 15 < buf.size) {
            val channels = buf[vorbisIdx + 10].toInt() and 0xFF
            val sampleRate = ByteBuffer.wrap(buf, vorbisIdx + 11, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int
            return AudioTechnicalMetadata(
                format = "OGG",
                sampleRateHz = sampleRate,
                bitDepth = 0,
                bitrateKbps = 0,
                channels = channels.coerceAtLeast(1),
                durationMs = 0L
            )
        }
        return AudioTechnicalMetadata(ext.uppercase(Locale.US), 0, 0, 0, 2, 0L)
    }

    private fun parseMp4AlacHeader(raf: RandomAccessFile, ext: String): AudioTechnicalMetadata? {
        val scanLen = minOf(raf.length(), 4096L).toInt()
        if (scanLen < 32) return null
        val buf = ByteArray(scanLen)
        raf.readFully(buf)
        val ascii = String(buf, Charsets.ISO_8859_1)
        val alacIdx = ascii.indexOf("alac")
        if (alacIdx >= 0) {
            return AudioTechnicalMetadata(
                format = "ALAC",
                sampleRateHz = 0,
                bitDepth = 16,
                bitrateKbps = 0,
                channels = 2,
                durationMs = 0L
            )
        }
        return AudioTechnicalMetadata(
            format = if (ext == "alac") "ALAC" else "M4A",
            sampleRateHz = 0,
            bitDepth = 0,
            bitrateKbps = 0,
            channels = 2,
            durationMs = 0L
        )
    }

    fun stableTrackId(path: String, cueTrackIndex: Int): Long {
        var hash = 1125899906842597L
        for (ch in path) {
            hash = 31L * hash + ch.code.toLong()
        }
        return hash xor (cueTrackIndex.toLong() shl 48)
    }

    private val NUMBER_REGEX = Regex("""[+-]?\d+(?:\.\d+)?""")
}
