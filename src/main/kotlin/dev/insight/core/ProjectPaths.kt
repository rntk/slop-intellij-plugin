package dev.insight.core

import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.io.OSAgnosticPathUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.agent.codeScopeRoots
import dev.insight.core.readSynchronously
import java.nio.file.Path

/** Maps project-relative paths to virtual files and back. Call inside a read action unless noted otherwise. */
internal object ProjectPaths {
    /**
     * Roots that persisted and displayed paths are made relative to: the project directory and `project.basePath`.
     * Other content roots (attached directories, modules or repositories outside the project directory) are left out
     * because files in two of them may share a relative path; their files keep absolute paths, which stay unique. Only a
     * project without a project directory falls back to its content root, and only when there is exactly one.
     * Safe from any thread.
     */
    fun rootPaths(project: Project): List<String> {
        val (projectDir, contentRoots) =
            readSynchronously {
                project.guessProjectDir()?.path to
                    ProjectRootManager
                        .getInstance(project)
                        .contentRoots
                        .map { it.path }
                        .distinct()
            }
        val primary = listOfNotNull(projectDir, project.basePath).distinct()
        return primary.ifEmpty { listOfNotNull(contentRoots.singleOrNull()) }
    }

    /** Non-blocking suspending variant of [rootPaths] for coroutine callers. */
    suspend fun rootPathsSuspending(project: Project): List<String> {
        val (projectDir, contentRoots) =
            readAction {
                project.guessProjectDir()?.path to
                    ProjectRootManager
                        .getInstance(project)
                        .contentRoots
                        .map { it.path }
                        .distinct()
            }
        val primary = listOfNotNull(projectDir, project.basePath).distinct()
        return primary.ifEmpty { listOfNotNull(contentRoots.singleOrNull()) }
    }

    /** The file or directory at [path] (`""` is the project root), or null. */
    fun find(
        project: Project,
        path: String,
    ): VirtualFile? {
        val input = path.trim().replace('\\', '/')
        if (input.startsWith('/') || Regex("^[A-Za-z]:").containsMatchIn(input) || input.split('/').any { it == ".." }) return null
        val normal = normalizeProjectPath(path)
        return codeScopeRoots(project).firstNotNullOfOrNull { root ->
            (if (normal.isEmpty()) root else root.findFileByRelativePath(normal))?.takeIf { contains(root, it) }
        }
    }

    /** The file at an absolute path under any project root, whatever file system the project lives on. */
    fun findAbsolute(
        project: Project,
        absolutePath: String,
    ): VirtualFile? =
        codeScopeRoots(project).firstNotNullOfOrNull { root ->
            root.fileSystem.findFileByPath(absolutePath)?.takeIf { contains(root, it) }
        }

    /** Resolves a relative or absolute [path] against any project root, or local FS if outside. */
    fun findRelativeOrAbsolute(
        project: Project,
        path: String,
    ): VirtualFile? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return null
        return if (OSAgnosticPathUtil.isAbsolute(trimmed)) {
            val normalized = trimmed.replace('\\', '/')
            findAbsolute(project, normalized) ?: LocalFileSystem.getInstance().findFileByPath(normalized)
        } else {
            find(project, trimmed)
        }
    }

    /** Both the visible path and its symlink-resolved target must be inside the same root. */
    internal fun contains(
        root: VirtualFile,
        file: VirtualFile,
    ): Boolean {
        if (!file.isValid || !VfsUtilCore.isAncestor(root, file, false)) return false
        val canonicalRoot = root.canonicalFile ?: return false
        val canonicalFile = file.canonicalFile ?: return false
        return VfsUtilCore.isAncestor(canonicalRoot, canonicalFile, false)
    }

    fun contains(
        project: Project,
        file: VirtualFile,
    ): Boolean = codeScopeRoots(project).any { contains(it, file) }

    /** [file]'s path relative to the first project root containing it; the absolute path when it is outside all of them. */
    fun relative(
        project: Project,
        file: VirtualFile,
    ): String =
        codeScopeRoots(project).firstNotNullOfOrNull { if (contains(it, file)) VfsUtilCore.getRelativePath(file, it) else null }
            ?: file.path

    /** [path] relative to the first matching root in [roots]; normalized [path] if outside all of them. */
    fun relativeToRoots(
        path: String,
        roots: Collection<String>,
    ): String {
        val normalized = path.replace('\\', '/')
        for (rawRoot in roots) {
            val root = rawRoot.replace('\\', '/').trimEnd('/')
            if (root.isEmpty()) continue
            if (normalized == root) return ""
            if (normalized.startsWith("$root/")) return normalized.substring(root.length + 1)
        }
        return normalized
    }

    /**
     * [path] relative to one of [rootPaths]; normalized [path] when outside them, so paths in different attached roots
     * never collide. Safe from any thread.
     */
    fun relative(
        project: Project,
        path: String,
    ): String = relativeToRoots(path, rootPaths(project))

    /** Non-blocking suspending variant of [relative] for coroutine callers. */
    suspend fun relativeSuspending(
        project: Project,
        path: String,
    ): String = relativeToRoots(path, rootPathsSuspending(project))

    /** Candidate normalized absolute paths for [path] resolved against each root in [roots]. */
    fun resolveInRoots(
        path: String,
        roots: Collection<String>,
    ): List<String> {
        val normalized = path.trim().replace('\\', '/')
        if (normalized.isEmpty()) return emptyList()
        if (OSAgnosticPathUtil.isAbsolute(normalized)) return listOf(normalizePath(normalized))
        return roots
            .mapNotNull { rawRoot ->
                val root = rawRoot.replace('\\', '/').trimEnd('/')
                if (root.isEmpty()) null else normalizePath("$root/$normalized")
            }.distinct()
    }

    private fun normalizePath(path: String): String =
        runCatching {
            Path
                .of(path)
                .normalize()
                .toString()
                .replace('\\', '/')
        }.getOrDefault(path.replace('\\', '/'))
}

/** A project-relative path with `/` separators and no leading `./` or `/` or trailing `/`; `""` is the project root. */
private fun normalizeProjectPath(path: String): String {
    var p = path.trim().replace('\\', '/')
    while (p.startsWith("./")) p = p.substring(2)
    p = p.trim('/')
    return if (p == ".") "" else p
}
