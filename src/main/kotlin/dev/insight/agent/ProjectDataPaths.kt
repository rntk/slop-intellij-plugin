package dev.insight.agent

import com.intellij.openapi.vfs.VirtualFile

/** Project-local Insight state excluded from automatic evidence collection. */
object ProjectDataPaths {
    private val generatedInsightDirectories = setOf(
        "review-cache", "canvas-sessions", "boards",
    )

    /** [path] is project-relative or absolute; unknown `.insight` children remain ordinary project content. */
    @JvmStatic
    fun isInternal(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        if (normalized != ".insight" && !normalized.startsWith(".insight/") && "/.insight/" !in normalized) return false
        val segments = normalized.split('/')
        return segments.indices.any { i ->
            segments[i] == ".insight" && segments.getOrNull(i + 1) in generatedInsightDirectories
        }
    }

    /** Checks both the VFS path and canonical path so symlinks into private Insight directories are also caught. */
    @JvmStatic
    fun isInternal(file: VirtualFile): Boolean =
        isInternal(file.path) || file.canonicalPath?.let(::isInternal) == true
}
