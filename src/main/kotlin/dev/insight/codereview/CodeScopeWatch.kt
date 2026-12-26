package dev.insight.codereview

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import dev.insight.agent.ProjectDataPaths
import dev.insight.model.CodeScope

/** Whether both scopes stand for the same files; how a scope is labelled does not count. */
internal fun CodeScope.sameFiles(other: CodeScope): Boolean =
    path == other.path &&
        absolutePath == other.absolutePath &&
        entry == other.entry &&
        excludes == other.excludes &&
        filePaths == other.filePaths

/**
 * Tells which file events concern [scope]. Immutable, so that a scope and its file filters are published together to VFS
 * listeners on any thread. [files] are the absolute paths of an entry file's dependencies or of a fixed list of files.
 */
internal class CodeScopeWatch(
    val scope: CodeScope,
    private val files: Set<String> = emptySet(),
) {
    private val root = scope.absolutePath.trimEnd('/')

    fun affectedBy(
        event: VFileEvent,
        isInContent: (VirtualFile) -> Boolean,
    ): Boolean {
        val path = event.path
        if (ProjectDataPaths.isInternal(path)) return false
        if (scope.filePaths != null) return path in files
        if (scope.entry) return path == scope.absolutePath || affectsDependencies(event, isInContent)
        if (!isReviewablePath(root, path)) return false
        val relative = scopeRelativePath(scope.path, root, path)
        if (path != root && scope.exclusions.excludes(relative, from = scope.path)) return false
        val file = event.file ?: return true
        if (!file.isValid) return true
        // Excluded folders (build output) are not content; their changes need no reload.
        return isInContent(file)
    }

    /**
     * An entry file's dependencies change when one of its files changes, or when a project file appears, which may resolve
     * a reference that resolved to nothing before.
     */
    private fun affectsDependencies(
        event: VFileEvent,
        isInContent: (VirtualFile) -> Boolean,
    ): Boolean {
        if (event.path in files) return true
        if (event !is VFileCreateEvent && event !is VFileMoveEvent && event !is VFileCopyEvent) return false
        if ("/.idea/" in event.path) return false
        val file = event.file ?: return true
        return file.isValid && isInContent(file)
    }
}
