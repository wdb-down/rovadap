package id.rovadap.core.scanner

import id.rovadap.core.model.AudioTrackItem
import java.io.File

internal data class CueEntry(
    val trackNumber: Int,
    val title: String,
    val performer: String?,
    val startMs: Long
)

/**
 * Basic .CUE sheet parser for splitting single-file FLAC/WAV/APE album images
 * into gapless virtual tracks using MediaItem clipping offsets.
 */
object CueSheetParser {

    private val TRACK_REGEX = Regex("""^\s*TRACK\s+(\d+)\s+AUDIO""", RegexOption.IGNORE_CASE)
    private val INDEX01_REGEX = Regex("""^\s*INDEX\s+01\s+(\d+):(\d+):(\d+)""", RegexOption.IGNORE_CASE)

    fun parse(cueFile: File, trackTemplateLoader: (File) -> AudioTrackItem?): List<AudioTrackItem> {
        if (!cueFile.isFile || !cueFile.canRead()) return emptyList()
        val lines = try {
            cueFile.readLines(Charsets.UTF_8)
        } catch (_: Throwable) {
            return emptyList()
        }

        var albumTitle: String? = null
        var albumPerformer: String? = null
        var currentAudioFileName: String? = null

        val sections = mutableListOf<Pair<String, List<CueEntry>>>()
        var currentEntries = mutableListOf<CueEntry>()

        var activeTrackNum = -1
        var activeTitle: String? = null
        var activePerformer: String? = null

        fun flushPendingFile() {
            val fileName = currentAudioFileName
            if (fileName != null && currentEntries.isNotEmpty()) {
                sections += fileName to currentEntries.toList()
            }
            currentEntries = mutableListOf()
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line.startsWith("FILE ", ignoreCase = true) -> {
                    flushPendingFile()
                    currentAudioFileName = extractQuotedOrToken(line.substring(5))
                    activeTrackNum = -1
                    activeTitle = null
                    activePerformer = null
                }

                line.startsWith("TITLE ", ignoreCase = true) -> {
                    val value = extractQuotedOrToken(line.substring(6))
                    if (activeTrackNum < 0) {
                        albumTitle = value
                    } else {
                        activeTitle = value
                    }
                }

                line.startsWith("PERFORMER ", ignoreCase = true) -> {
                    val value = extractQuotedOrToken(line.substring(10))
                    if (activeTrackNum < 0) {
                        albumPerformer = value
                    } else {
                        activePerformer = value
                    }
                }

                else -> {
                    val trackMatch = TRACK_REGEX.find(line)
                    if (trackMatch != null) {
                        activeTrackNum = trackMatch.groupValues[1].toIntOrNull() ?: (currentEntries.size + 1)
                        activeTitle = null
                        activePerformer = null
                        continue
                    }

                    val indexMatch = INDEX01_REGEX.find(line)
                    if (indexMatch != null && activeTrackNum > 0) {
                        val min = indexMatch.groupValues[1].toLongOrNull() ?: 0L
                        val sec = indexMatch.groupValues[2].toLongOrNull() ?: 0L
                        val frames = indexMatch.groupValues[3].toLongOrNull() ?: 0L
                        val startMs = (min * 60L + sec) * 1000L + (frames * 1000L) / 75L

                        currentEntries += CueEntry(
                            trackNumber = activeTrackNum,
                            title = activeTitle ?: "Track $activeTrackNum",
                            performer = activePerformer,
                            startMs = startMs
                        )
                    }
                }
            }
        }
        flushPendingFile()

        val parentDir = cueFile.parentFile ?: return emptyList()
        val result = mutableListOf<AudioTrackItem>()

        for ((audioFileName, entries) in sections) {
            val audioFile = File(parentDir, audioFileName)
            if (!audioFile.isFile) continue
            val baseTrack = trackTemplateLoader(audioFile) ?: continue

            for (i in entries.indices) {
                val entry = entries[i]
                val nextStartMs = entries.getOrNull(i + 1)?.startMs ?: baseTrack.durationMs
                val endMs = if (nextStartMs > entry.startMs) nextStartMs else -1L
                val clipDuration = if (endMs > entry.startMs) endMs - entry.startMs else {
                    (baseTrack.durationMs - entry.startMs).coerceAtLeast(0L)
                }

                result += baseTrack.copy(
                    id = AudioFileHeaderParser.stableTrackId(audioFile.absolutePath, entry.trackNumber),
                    title = entry.title,
                    artist = entry.performer ?: albumPerformer ?: baseTrack.artist,
                    album = albumTitle ?: baseTrack.album,
                    trackNumber = entry.trackNumber,
                    durationMs = clipDuration,
                    cueStartMs = entry.startMs,
                    cueEndMs = endMs
                )
            }
        }

        return result
    }

    internal fun parseCueTimestampMs(timestamp: String): Long {
        val parts = timestamp.trim().split(":")
        if (parts.size != 3) return 0L
        val min = parts[0].toLongOrNull() ?: 0L
        val sec = parts[1].toLongOrNull() ?: 0L
        val frames = parts[2].toLongOrNull() ?: 0L
        return (min * 60L + sec) * 1000L + (frames * 1000L) / 75L
    }

    private fun extractQuotedOrToken(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("\"")) {
            val endQuote = trimmed.indexOf('"', startIndex = 1)
            if (endQuote > 1) return trimmed.substring(1, endQuote)
        }
        return trimmed.substringBefore(' ').trim('"')
    }
}
