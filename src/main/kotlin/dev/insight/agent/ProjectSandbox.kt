package dev.insight.agent

import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileFilter
import com.intellij.openapi.vfs.toNioPathOrNull
import dev.insight.core.ProjectFileIgnore
import dev.insight.core.sortedByKeyOnce
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.PathMatcher

/**
 * The single gate between model-supplied paths and the user's disk. Every chat tool that lists, searches, reads, or
 * shows project files goes through here, because the IDE runs unsandboxed with the user's permissions.
 *
 * A file is available only when all of these hold:
 * - it is under the project directory, by VFS path and, on the local disk, by symlink-resolved real path;
 * - it is project content (not excluded or build output), not VCS-ignored, and not an ignored file type;
 * - neither its path nor its real path names credentials, keys, VCS/IDE metadata, or private Insight data.
 *
 * Content roots outside the project directory are never reachable. A project directory that is a filesystem root, the
 * home directory or one of its ancestors exposes nothing. Lookups need a read action; [text] takes its own.
 *
 * Code that captures file content for a model on its own (review snapshots, context picks) applies the location and name
 * rules alone through [locationDenial], [locationDenials], and [loadText], and keeps its own scope rules.
 */
internal class ProjectSandbox(
    val project: Project,
    private val projectDirectory: () -> VirtualFile? = { project.guessProjectDir() },
) {
    private val index: ProjectFileIndex get() = ProjectFileIndex.getInstance(project)
    private val ignore = ProjectFileIgnore(project)

    /** The project directory and its real location on disk (null for in-memory file systems in tests). */
    private class Scope(
        val root: VirtualFile,
        val realRoot: Path?,
    )

    private fun scope(): Scope {
        val root = projectDirectory()?.takeIf { it.isValid && it.isDirectory } ?: throw ToolInputException(NO_PROJECT)
        if (!root.isOnLocalDisk) return Scope(root, null)
        val realRoot = root.toNioPathOrNull()?.let(SandboxPaths::realRoot) ?: throw ToolInputException(NO_PROJECT)
        SandboxPaths.rootDenial(realRoot, home())?.let { throw ToolInputException(it) }
        return Scope(root, realRoot)
    }

    private fun home(): Path? = System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { SandboxPaths.realRoot(Path.of(it)) }

    /** Path relative to the project directory; "." for the directory itself. */
    fun display(file: VirtualFile): String = projectDirectory()?.let { VfsUtilCore.getRelativePath(file, it)?.ifEmpty { "." } } ?: file.path

    /** Resolves a model-supplied path to an available project file or directory, or throws [ToolInputException]. */
    fun resolve(path: String): VirtualFile {
        val scope = scope()
        val relative = SandboxPaths.relativize(path, scope.root.path, SystemInfo.isFileSystemCaseSensitive)
        val file =
            (if (relative.isEmpty()) scope.root else scope.root.findFileByRelativePath(relative))
                ?: throw ToolInputException("No project file or directory at '$path'.")
        denial(file, scope, fresh = true)?.let {
            throw ToolInputException(
                if (it ==
                    NOT_CONTENT
                ) {
                    "No project file or directory at '$path'."
                } else {
                    it
                },
            )
        }
        return file
    }

    /** Available files under [directory] (default: the project directory) whose names match [matcher], in path order. */
    fun contentFiles(
        directory: VirtualFile?,
        matcher: PathMatcher?,
    ): List<VirtualFile> {
        val scope = scope()
        val base = directory ?: scope.root
        // A project directory can contain module roots without being indexed as content itself.
        val starts =
            if (base == scope.root && !index.isInContent(base)) {
                ProjectRootManager.getInstance(project).contentRoots.filter { denial(it, scope, fresh = false) == null }
            } else {
                if (denial(base, scope, fresh = false) != null) return emptyList()
                listOf(base)
            }
        val found = mutableListOf<VirtualFile>()
        // Prune withheld directories (such as .git or a symlink leaving the project) instead of walking them.
        val prune = VirtualFileFilter { !it.isDirectory || denial(it, scope, fresh = false) == null }
        for (start in starts) {
            index.iterateContentUnderDirectory(start, { file ->
                ProgressManager.checkCanceled()
                if (!file.isDirectory &&
                    (matcher == null || matcher.matches(Path.of(file.name))) &&
                    denial(file, scope, fresh = false) == null
                ) {
                    found += file
                }
                true
            }, prune)
        }
        return found.distinct().sortedByKeyOnce(::display)
    }

    /**
     * Why [file] is withheld by location or name, or null: it must be under the project directory, by VFS path and by real
     * path, and neither may name credentials, keys, VCS/IDE metadata, or private Insight data. Unlike [resolve], it does not
     * judge project content or ignore rules, so callers keep their own. [fresh] resolves the real path on disk. Never throws.
     */
    fun locationDenial(
        file: VirtualFile,
        fresh: Boolean = true,
    ): String? = locationDenials(fresh)(file)

    /**
     * [locationDenial] for many files: resolves the project directory once. Without [fresh] the disk is consulted only for
     * files below a symlink the VFS knows, which keeps walks cheap; check each file again with [locationDenial] before
     * reading it.
     */
    fun locationDenials(fresh: Boolean = false): (VirtualFile) -> String? {
        val (scope, why) = scopeOrDenial()
        if (scope == null) return { why }
        return { locationDenial(it, scope, fresh) }
    }

    /**
     * Why the absolute [path] of a changed file is withheld by location or name, or null. A file that is not in the VFS
     * needs this form. With [onDisk] the real path is resolved too, so use it for files about to be read from disk and not
     * for content read from VCS objects.
     */
    fun locationDenial(
        path: String,
        onDisk: Boolean,
    ): String? = pathLocationDenials()(path, onDisk)

    /** [locationDenial] by path for many changed files: resolves the project directory once. */
    fun pathLocationDenials(): (path: String, onDisk: Boolean) -> String? {
        val (scope, why) = scopeOrDenial()
        if (scope == null) return { _, _ -> why }
        return { path, onDisk -> pathLocationDenial(path, onDisk, scope) }
    }

    private fun pathLocationDenial(
        path: String,
        onDisk: Boolean,
        scope: Scope,
    ): String? {
        val relative =
            try {
                SandboxPaths.relativize(path, scope.root.path, SystemInfo.isFileSystemCaseSensitive)
            } catch (e: ToolInputException) {
                return e.message.orEmpty()
            }
        SandboxPaths.nameDenial(relative)?.let { return it }
        if (!onDisk || scope.realRoot == null) return null
        val real =
            try {
                Path.of(path)
            } catch (_: InvalidPathException) {
                return SandboxPaths.OUTSIDE
            }
        return SandboxPaths.realPathDenial(scope.realRoot, real)
    }

    /** The project directory scope, else why there is none; takes its own read action. */
    private fun scopeOrDenial(): Pair<Scope?, String> =
        runReadAction {
            try {
                scope() to ""
            } catch (e: ToolInputException) {
                null to e.message.orEmpty()
            }
        }

    /** Text of [file] read from disk for a model, or null when [locationDenial] withholds it. Throws [IOException] like a read. */
    fun loadText(file: VirtualFile): String? = if (locationDenial(file) == null) VfsUtilCore.loadText(file) else null

    /**
     * Current text of an available [file], including unsaved edits; null when it is withheld, binary, or too large.
     * The real path is checked on disk again right before reading, so a symlink swapped after listing cannot escape.
     */
    suspend fun text(file: VirtualFile): String? {
        val (scope, cached) =
            readAction {
                val scope = scope()
                val readable =
                    file.isValid &&
                        !file.isDirectory &&
                        denial(file, scope, fresh = false) == null &&
                        !file.fileType.isBinary &&
                        file.length <= MAX_FILE_BYTES
                if (!readable) return@readAction null
                scope to FileDocumentManager.getInstance().getCachedDocument(file)?.immutableCharSequence
            } ?: return null
        return withContext(Dispatchers.IO) {
            if (scope.realRoot != null) {
                val path = file.toNioPathOrNull() ?: return@withContext null
                if (SandboxPaths.realPathDenial(scope.realRoot, path) != null) return@withContext null
            }
            cached?.toString() ?: VfsUtilCore.loadText(file)
        }
    }

    /**
     * Why [file] is withheld, or null when available. [fresh] re-resolves the real path on disk; otherwise the disk is
     * consulted only when the VFS knows a symlink between [file] and the project directory.
     */
    private fun denial(
        file: VirtualFile,
        scope: Scope,
        fresh: Boolean,
    ): String? {
        locationDenial(file, scope, fresh)?.let { return it }
        if (!index.isInContent(file)) return NOT_CONTENT
        if (ProjectDataPaths.isInternal(file)) return SandboxPaths.PRIVATE
        val target = file.canonicalFile
        if (ignore.isIgnored(file) || (target != null && target != file && ignore.isIgnored(target))) return IGNORED
        return null
    }

    private fun locationDenial(
        file: VirtualFile,
        scope: Scope,
        fresh: Boolean,
    ): String? {
        if (!file.isValid) return NOT_CONTENT
        if (!VfsUtilCore.isAncestor(scope.root, file, false)) return SandboxPaths.OUTSIDE
        val relative = VfsUtilCore.getRelativePath(file, scope.root) ?: return SandboxPaths.OUTSIDE
        SandboxPaths.nameDenial(relative, file.isDirectory)?.let { return it }
        if (scope.realRoot != null) {
            if (!file.isOnLocalDisk) return SandboxPaths.OUTSIDE
            if (fresh || hasSymlink(file, scope.root)) {
                val path = file.toNioPathOrNull() ?: return SandboxPaths.OUTSIDE
                SandboxPaths.realPathDenial(scope.realRoot, path)?.let { return it }
            }
        }
        return null
    }

    private fun hasSymlink(
        file: VirtualFile,
        root: VirtualFile,
    ): Boolean {
        var current: VirtualFile? = file
        while (current != null && current != root) {
            if (current.`is`(VFileProperty.SYMLINK)) return true
            current = current.parent
        }
        return current == null
    }

    private val VirtualFile.isOnLocalDisk: Boolean get() = fileSystem.protocol == LocalFileSystem.PROTOCOL

    companion object {
        const val MAX_FILE_BYTES = 2L * 1024 * 1024
        private const val NO_PROJECT = "No project directory is open on the local disk; project files are not available."
        private const val NOT_CONTENT = "That path is not project content."
        private const val IGNORED = "That path is ignored and is not available as project context."
    }
}
