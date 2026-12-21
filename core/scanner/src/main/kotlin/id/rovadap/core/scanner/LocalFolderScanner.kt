package id.rovadap.core.scanner

import android.content.Context
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.model.FolderContents
import id.rovadap.core.model.MusicFolder
import id.rovadap.core.model.StorageRoot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Direct folder-based audio scanner accelerated by MediaStore batch queries and
 * equipped with FUSE root fallback for Android 11-13 Custom ROMs where root readdir
 * returns empty even when subdirectories (/Music, /Download) are readable.
 */
class LocalFolderScanner(private val context: Context) {

    private val knownRootSubdirs = listOf(
        "Music", "Download", "Downloads", "Audiobooks",
        "Podcasts", "Documents", "FLAC", "Audio"
    )

    suspend fun discoverAllMusicFolders(roots: List<StorageRoot>): List<MusicFolder> =
        withContext(Dispatchers.IO) {
            val discovered = linkedMapOf<String, MusicFolder>()

            // 1. Instant MediaStore discovery across Internal Storage & SD Card
            for (folder in MediaStoreAudioScanner.discoverAudioFolders(context)) {
                discovered[folder.path] = folder
            }

            // 2. Direct filesystem probe of standard directories (catches unindexed FLAC/CUE folders)
            for (root in roots) {
                val rootDir = File(root.path)
                val topLevelCandidates = mutableListOf<File>()
                val listed = rootDir.listFiles()
                if (!listed.isNullOrEmpty()) {
                    topLevelCandidates.addAll(listed.filter { it.isDirectory && !it.name.startsWith(".") })
                } else {
                    for (subName in knownRootSubdirs) {
                        val sub = File(rootDir, subName)
                        if (sub.isDirectory && sub.canRead()) {
                            topLevelCandidates += sub
                        }
                    }
                }

                for (dir in topLevelCandidates) {
                    inspectShallowAudioFolder(dir, discovered)
                    dir.listFiles()?.forEach { nested ->
                        if (nested.isDirectory && !nested.name.startsWith(".") && nested.canRead()) {
                            inspectShallowAudioFolder(nested, discovered)
                        }
                    }
                }
            }

            discovered.values.sortedBy { it.name.lowercase(Locale.US) }
        }

    private fun inspectShallowAudioFolder(dir: File, out: MutableMap<String, MusicFolder>) {
        if (!dir.isDirectory || !dir.canRead()) return
        val children = dir.listFiles() ?: return
        var audioCount = 0
        var subCount = 0
        for (child in children) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                subCount++
            } else if (AudioFileHeaderParser.isSupportedAudioFile(child) ||
                child.extension.equals("cue", ignoreCase = true)
            ) {
                audioCount++
            }
        }
        if (audioCount > 0) {
            val existing = out[dir.absolutePath]
            out[dir.absolutePath] = MusicFolder(
                path = dir.absolutePath,
                name = dir.name,
                trackCount = maxOf(audioCount, existing?.trackCount ?: 0),
                subFolderCount = subCount
            )
        }
    }

    suspend fun browseFolder(folderPath: String, rootPaths: Set<String>): FolderContents =
        withContext(Dispatchers.IO) {
            val dir = File(folderPath)
            val isRoot = dir.absolutePath in rootPaths
            val rawChildren = if (dir.exists() && dir.isDirectory && dir.canRead()) {
                dir.listFiles().orEmpty().toList()
            } else {
                emptyList()
            }

            // FUSE fallback: if storage root readdir returns empty, probe standard dirs + MediaStore roots
            val children = if (rawChildren.isEmpty() && isRoot) {
                buildFuseRootFallbackChildren(dir)
            } else {
                rawChildren
            }

            val subFolders = mutableListOf<MusicFolder>()
            val audioFiles = mutableListOf<File>()
            val cueFiles = mutableListOf<File>()

            for (child in children) {
                if (child.name.startsWith(".")) continue
                when {
                    child.isDirectory && child.canRead() -> {
                        val subChildren = child.listFiles()
                        var audioCount = 0
                        var dirCount = 0
                        if (subChildren != null) {
                            for (grandChild in subChildren) {
                                if (grandChild.name.startsWith(".")) continue
                                if (grandChild.isDirectory) {
                                    dirCount++
                                } else if (AudioFileHeaderParser.isSupportedAudioFile(grandChild)) {
                                    audioCount++
                                }
                            }
                        }
                        subFolders += MusicFolder(
                            path = child.absolutePath,
                            name = child.name,
                            trackCount = audioCount,
                            subFolderCount = dirCount
                        )
                    }

                    AudioFileHeaderParser.isSupportedAudioFile(child) -> {
                        audioFiles += child
                    }

                    child.isFile && child.extension.lowercase(Locale.US) == "cue" -> {
                        cueFiles += child
                    }
                }
            }

            subFolders.sortBy { it.name.lowercase(Locale.US) }

            val mediaStoreMap = MediaStoreAudioScanner.queryFolderMetadataMap(context, dir.absolutePath)
            val parsedCache = mutableMapOf<String, AudioTrackItem>()

            fun loadAudioTemplate(file: File): AudioTrackItem {
                return parsedCache.getOrPut(file.absolutePath) {
                    AudioFileHeaderParser.parseTrackFast(
                        file = file,
                        mediaStoreRow = mediaStoreMap[file.absolutePath],
                        includeReplayGain = false
                    )
                }
            }

            val tracks = mutableListOf<AudioTrackItem>()
            val cueReferencedFiles = mutableSetOf<String>()

            for (cueFile in cueFiles.sortedBy { it.name.lowercase(Locale.US) }) {
                val cueTracks = CueSheetParser.parse(cueFile) { referenced ->
                    loadAudioTemplate(referenced)
                }
                if (cueTracks.isNotEmpty()) {
                    tracks.addAll(cueTracks)
                    cueTracks.forEach { cueReferencedFiles += it.filePath }
                }
            }

            for (audioFile in audioFiles.sortedBy { it.name.lowercase(Locale.US) }) {
                if (audioFile.absolutePath !in cueReferencedFiles) {
                    tracks += loadAudioTemplate(audioFile)
                }
            }

            // Fallback to MediaStore entries if direct readdir returned no files on scoped storage
            if (tracks.isEmpty() && mediaStoreMap.isNotEmpty()) {
                mediaStoreMap.values.forEach { row ->
                    tracks += MediaStoreAudioScanner.toFallbackTrackItem(row)
                }
            }

            tracks.sortWith(
                compareBy<AudioTrackItem>(
                    { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                    { it.fileName.lowercase(Locale.US) },
                    { it.cueStartMs }
                )
            )

            val parentPath = if (isRoot) {
                null
            } else {
                dir.parentFile?.takeIf { it.canRead() }?.absolutePath
            }

            FolderContents(
                currentPath = dir.absolutePath,
                parentPath = parentPath,
                subFolders = subFolders,
                tracks = tracks
            )
        }

    private fun buildFuseRootFallbackChildren(rootDir: File): List<File> {
        val candidates = linkedMapOf<String, File>()
        for (name in knownRootSubdirs) {
            val f = File(rootDir, name)
            if (f.exists() && f.isDirectory && f.canRead()) {
                candidates[f.absolutePath] = f
            }
        }
        val rootPrefix = rootDir.absolutePath.trimEnd('/') + "/"
        for (msFolder in MediaStoreAudioScanner.discoverAudioFolders(context)) {
            if (msFolder.path.startsWith(rootPrefix)) {
                val relativeFirst = msFolder.path.removePrefix(rootPrefix).substringBefore('/')
                if (relativeFirst.isNotBlank()) {
                    val topChild = File(rootDir, relativeFirst)
                    if (topChild.isDirectory && topChild.canRead()) {
                        candidates[topChild.absolutePath] = topChild
                    }
                }
            }
        }
        return candidates.values.toList()
    }
}
