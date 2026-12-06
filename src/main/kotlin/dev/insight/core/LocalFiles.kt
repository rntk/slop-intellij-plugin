package dev.insight.core

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Refreshes [absolutePaths] in the local VFS off the EDT and returns each path mapped to its valid file, or null.
 * Must be called outside any read action because synchronous VFS refresh cannot run under a read lock.
 */
internal suspend fun refreshLocalFiles(absolutePaths: Collection<String>): Map<String, VirtualFile?> {
    if (absolutePaths.isEmpty()) return emptyMap()
    val distinct = absolutePaths.distinct()
    return withContext(Dispatchers.IO) {
        val files = LocalFileSystem.getInstance()
        val normalized = distinct.associateWith { it.replace('\\', '/') }
        val cached = normalized.mapValues { (_, path) -> if (path.isEmpty()) null else files.findFileByPath(path) }
        val known = cached.values.filterNotNull().distinct()
        if (known.isNotEmpty()) VfsUtil.markDirtyAndRefresh(false, false, false, *known.toTypedArray())
        buildMap(distinct.size) {
            for (raw in distinct) {
                val path = normalized.getValue(raw)
                val file =
                    if (path.isEmpty()) {
                        null
                    } else {
                        cached[raw]?.takeIf { it.isValid }
                            ?: run {
                                coroutineContext.ensureActive()
                                files.refreshAndFindFileByPath(path)
                            }
                    }
                put(raw, file?.takeIf { it.isValid && !it.isDirectory })
            }
        }
    }
}
