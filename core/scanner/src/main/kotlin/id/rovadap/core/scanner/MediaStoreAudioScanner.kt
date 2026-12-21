package id.rovadap.core.scanner

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.model.MusicFolder
import java.io.File
import java.util.Locale

internal data class MediaStoreTrackRow(
    val mediaId: Long,
    val dataPath: String,
    val contentUri: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val trackNumber: Int,
    val durationMs: Long,
    val sizeBytes: Long,
    val bitrateBps: Int,
    val mimeType: String?
)

/**
 * Fast SQLite-backed audio discovery via MediaStore for:
 * 1) Automatically discovering all music folders on Internal Storage & SD Cards
 *    (even on Custom ROM FUSE mounts where root readdir returns empty).
 * 2) Batch-loading metadata in ~15ms for folders with 500-2000+ tracks instead
 *    of invoking MediaMetadataRetriever sequentially per file.
 */
object MediaStoreAudioScanner {

    fun discoverAudioFolders(context: Context): List<MusicFolder> {
        val folderCounts = linkedMapOf<String, Int>()
        val projection = arrayOf(MediaStore.Audio.Media.DATA)
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 OR ${MediaStore.Audio.Media.DATA} LIKE '%.flac' OR ${MediaStore.Audio.Media.DATA} LIKE '%.opus' OR ${MediaStore.Audio.Media.DATA} LIKE '%.wav'"

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                null
            )?.use { cursor ->
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                if (dataCol < 0) return@use
                while (cursor.moveToNext()) {
                    val path = cursor.getString(dataCol) ?: continue
                    val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ext !in AudioFileHeaderParser.SUPPORTED_EXTENSIONS) continue
                    val parent = File(path).parent ?: continue
                    folderCounts[parent] = (folderCounts[parent] ?: 0) + 1
                }
            }
        } catch (_: Throwable) {
        }

        return folderCounts.entries
            .map { (path, count) ->
                val dir = File(path)
                MusicFolder(
                    path = path,
                    name = dir.name.ifBlank { path },
                    trackCount = count,
                    subFolderCount = 0
                )
            }
            .sortedBy { it.name.lowercase(Locale.US) }
    }

    fun queryAllTracks(context: Context): List<AudioTrackItem> {
        val tracks = mutableListOf<AudioTrackItem>()
        val cols = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            cols += MediaStore.Audio.Media.BITRATE
        }
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 OR ${MediaStore.Audio.Media.DATA} LIKE '%.flac' OR ${MediaStore.Audio.Media.DATA} LIKE '%.opus' OR ${MediaStore.Audio.Media.DATA} LIKE '%.wav'"

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                cols.toTypedArray(),
                selection,
                null,
                "${MediaStore.Audio.Media.TITLE} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                val titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val trackCol = cursor.getColumnIndex(MediaStore.Audio.Media.TRACK)
                val durCol = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val sizeCol = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                val bitrateCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.BITRATE)
                } else {
                    -1
                }

                while (cursor.moveToNext()) {
                    val data = cursor.getString(dataCol) ?: continue
                    val ext = data.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ext !in AudioFileHeaderParser.SUPPORTED_EXTENSIONS) continue

                    val mediaId = cursor.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        mediaId
                    ).toString()
                    val rawTrack = if (trackCol >= 0) cursor.getInt(trackCol) else 0
                    val trackNum = if (rawTrack >= 1000) rawTrack % 1000 else rawTrack

                    val row = MediaStoreTrackRow(
                        mediaId = mediaId,
                        dataPath = data,
                        contentUri = contentUri,
                        title = if (titleCol >= 0) cursor.getString(titleCol) else null,
                        artist = if (artistCol >= 0) cursor.getString(artistCol) else null,
                        album = if (albumCol >= 0) cursor.getString(albumCol) else null,
                        trackNumber = trackNum,
                        durationMs = if (durCol >= 0) cursor.getLong(durCol) else 0L,
                        sizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L,
                        bitrateBps = if (bitrateCol >= 0) cursor.getInt(bitrateCol) else 0,
                        mimeType = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    )
                    tracks += toFallbackTrackItem(row)
                }
            }
        } catch (_: Throwable) {
        }
        return tracks
    }

    internal fun queryFolderMetadataMap(
        context: Context,
        folderPath: String
    ): Map<String, MediaStoreTrackRow> {
        val result = HashMap<String, MediaStoreTrackRow>()
        val normalizedPrefix = if (folderPath.endsWith("/")) folderPath else "$folderPath/"

        val cols = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            cols += MediaStore.Audio.Media.BITRATE
        }

        val selection = "${MediaStore.Audio.Media.DATA} LIKE ?"
        val selectionArgs = arrayOf("$normalizedPrefix%")

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                cols.toTypedArray(),
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                val titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val trackCol = cursor.getColumnIndex(MediaStore.Audio.Media.TRACK)
                val durCol = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val sizeCol = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                val bitrateCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.BITRATE)
                } else {
                    -1
                }

                while (cursor.moveToNext()) {
                    val data = cursor.getString(dataCol) ?: continue
                    val parent = data.substringBeforeLast('/', "")
                    if (parent != folderPath.trimEnd('/')) continue

                    val mediaId = cursor.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        mediaId
                    ).toString()

                    val rawTrack = if (trackCol >= 0) cursor.getInt(trackCol) else 0
                    val trackNum = if (rawTrack >= 1000) rawTrack % 1000 else rawTrack

                    result[data] = MediaStoreTrackRow(
                        mediaId = mediaId,
                        dataPath = data,
                        contentUri = contentUri,
                        title = if (titleCol >= 0) cursor.getString(titleCol) else null,
                        artist = if (artistCol >= 0) cursor.getString(artistCol) else null,
                        album = if (albumCol >= 0) cursor.getString(albumCol) else null,
                        trackNumber = trackNum,
                        durationMs = if (durCol >= 0) cursor.getLong(durCol) else 0L,
                        sizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L,
                        bitrateBps = if (bitrateCol >= 0) cursor.getInt(bitrateCol) else 0,
                        mimeType = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    internal fun toFallbackTrackItem(row: MediaStoreTrackRow): AudioTrackItem {
        val file = File(row.dataPath)
        val ext = file.extension.lowercase(Locale.US)
        val format = when (ext) {
            "alac" -> "ALAC"
            "flac" -> "FLAC"
            "wav" -> "WAV"
            "opus" -> "OPUS"
            "ogg" -> "OGG"
            "m4a" -> "M4A"
            "mp3" -> "MP3"
            else -> ext.uppercase(Locale.US)
        }
        val bitrateKbps = when {
            row.bitrateBps > 0 -> row.bitrateBps / 1000
            row.durationMs > 0L && row.sizeBytes > 0L -> ((row.sizeBytes * 8L) / row.durationMs).toInt()
            else -> 0
        }
        val uriString = if (file.canRead()) Uri.fromFile(file).toString() else row.contentUri
        val artistName = row.artist?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: "Unknown Artist"

        return AudioTrackItem(
            id = AudioFileHeaderParser.stableTrackId(row.dataPath, 0),
            title = TrackTitleCleaner.clean(
                rawTitle = row.title?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension,
                fileName = file.name,
                artist = artistName
            ),
            artist = artistName,
            album = row.album?.takeIf { it.isNotBlank() } ?: (file.parentFile?.name ?: "Unknown Album"),
            trackNumber = row.trackNumber,
            uriString = uriString,
            filePath = row.dataPath,
            folderPath = file.parentFile?.absolutePath.orEmpty(),
            fileName = file.name,
            durationMs = row.durationMs,
            format = format,
            sampleRateHz = if (ext == "opus") 48000 else 0,
            bitDepth = 0,
            bitrateKbps = bitrateKbps,
            channels = 2
        )
    }
}
