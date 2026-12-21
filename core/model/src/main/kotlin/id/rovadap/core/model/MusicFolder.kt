package id.rovadap.core.model

/**
 * Represents a directory or storage root in the local folder browser.
 */
data class MusicFolder(
    val path: String,
    val name: String,
    val trackCount: Int = 0,
    val subFolderCount: Int = 0,
    val isStorageRoot: Boolean = false
)

/**
 * Snapshot of a browsed directory's contents.
 */
data class FolderContents(
    val currentPath: String,
    val parentPath: String?,
    val subFolders: List<MusicFolder>,
    val tracks: List<AudioTrackItem>
)

/**
 * Mounted storage volume (Internal or removable SD Card).
 */
data class StorageRoot(
    val path: String,
    val label: String,
    val isRemovable: Boolean
)
