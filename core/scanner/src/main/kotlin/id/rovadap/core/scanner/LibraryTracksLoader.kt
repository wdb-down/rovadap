package id.rovadap.core.scanner

import android.content.Context
import id.rovadap.core.model.AudioTrackItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Shared loader returning all ungrouped audio tracks on the device,
 * preferring fast MediaStore query with automatic folder-scanner fallback.
 */
object LibraryTracksLoader {

    suspend fun loadAllTracks(
        context: Context,
        storageRootsProvider: StorageRootsProvider,
        folderScanner: LocalFolderScanner
    ): List<AudioTrackItem> = withContext(Dispatchers.IO) {
        val fromMediaStore = MediaStoreAudioScanner.queryAllTracks(context)
        if (fromMediaStore.isNotEmpty()) {
            return@withContext fromMediaStore.sortedBy { it.title.lowercase(Locale.US) }
        }

        val roots = storageRootsProvider.getStorageRoots()
        val folders = folderScanner.discoverAllMusicFolders(roots)
        val rootSet = roots.map { it.path }.toSet()
        val collected = mutableListOf<AudioTrackItem>()
        for (folder in folders) {
            collected += folderScanner.browseFolder(folder.path, rootSet).tracks
        }
        collected.sortedBy { it.title.lowercase(Locale.US) }
    }
}
