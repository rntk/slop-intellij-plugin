package dev.insight.agent

import com.intellij.openapi.vfs.VirtualFile
import dev.insight.storage.InsightPaths

/** Project-local Insight state excluded from automatic evidence collection. */
object ProjectDataPaths {
    private val generatedInsightDirectories =
        setOf(
            InsightPaths.REVIEW_CACHE,
            InsightPaths.CANVAS_SESSIONS,
            InsightPaths.LEGACY_BOARDS,
        )

    /** [path] is project-relative or absolute; unknown `.insight` children remain ordinary project content. */
    @JvmStatic
    fun isInternal(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        val local = InsightPaths.PROJECT_LOCAL_DIR
        if (normalized != local && !normalized.startsWith("$local/") && "/$local/" !in normalized) return false
        val segments = normalized.split('/')
        return segments.indices.any { i ->
            segments[i] == local && segments.getOrNull(i + 1) in generatedInsightDirectories
        }
    }

    /** Checks both the VFS path and canonical path so symlinks into private Insight directories are also caught. */
    @JvmStatic
    fun isInternal(file: VirtualFile): Boolean = isInternal(file.path) || file.canonicalPath?.let(::isInternal) == true
}
