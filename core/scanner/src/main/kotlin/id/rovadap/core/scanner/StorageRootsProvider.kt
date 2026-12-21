package id.rovadap.core.scanner

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import id.rovadap.core.model.StorageRoot
import java.io.File

/**
 * Discovers mounted local storage roots (Internal Storage and removable SD Cards)
 * safely across API 29-33.
 */
class StorageRootsProvider(private val context: Context) {

    fun getStorageRoots(): List<StorageRoot> {
        val roots = linkedMapOf<String, StorageRoot>()

        val primaryDir = Environment.getExternalStorageDirectory()
        if (primaryDir.exists() && primaryDir.canRead()) {
            roots[primaryDir.absolutePath] = StorageRoot(
                path = primaryDir.absolutePath,
                label = "Internal Storage",
                isRemovable = false
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            storageManager?.storageVolumes?.forEach { volume ->
                val dir = volume.directory ?: return@forEach
                if (!dir.exists() || !dir.canRead()) return@forEach
                val path = dir.absolutePath
                if (!roots.containsKey(path)) {
                    val label = if (volume.isRemovable) {
                        volume.getDescription(context)?.takeIf { it.isNotBlank() } ?: "SD Card"
                    } else {
                        "Internal Storage"
                    }
                    roots[path] = StorageRoot(
                        path = path,
                        label = label,
                        isRemovable = volume.isRemovable
                    )
                }
            }
        }

        // Fallback & Android 10 (API 29) removable SD Card discovery via getExternalFilesDirs
        context.getExternalFilesDirs(null).forEachIndexed { index, appDir ->
            val root = extractVolumeRoot(appDir) ?: return@forEachIndexed
            if (!roots.containsKey(root.absolutePath) && root.canRead()) {
                val isRemovable = index > 0 || Environment.isExternalStorageRemovable(root)
                roots[root.absolutePath] = StorageRoot(
                    path = root.absolutePath,
                    label = if (isRemovable) "SD Card" else "Internal Storage",
                    isRemovable = isRemovable
                )
            }
        }

        return roots.values.toList()
    }

    private fun extractVolumeRoot(appExternalDir: File?): File? {
        if (appExternalDir == null) return null
        val path = appExternalDir.absolutePath
        val markerIndex = path.indexOf("/Android/data/")
        if (markerIndex <= 0) return null
        return File(path.substring(0, markerIndex))
    }
}
