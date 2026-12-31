package dev.insight.codereview

import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.GeneratedSourcesFilter
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.toNioPathOrNull
import dev.insight.agent.ProjectDataPaths
import dev.insight.agent.ProjectSandbox
import dev.insight.core.ProjectFileIgnore
import dev.insight.core.codeScopeRoots
import dev.insight.core.readSynchronously
import dev.insight.model.CodeExclusions
import dev.insight.model.CodeFile
import dev.insight.model.CodeLimits
import dev.insight.model.CodeScope
import dev.insight.model.CodeScopeListing
import dev.insight.model.CodeSnapshot
import dev.insight.model.CodeTextSpill
import dev.insight.model.CodeTextStore
import dev.insight.model.SkipReason
import dev.insight.model.SkippedFile
import dev.insight.model.chunkSource
import dev.insight.model.isMinified
import dev.insight.model.reviewFingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files

private val LOG = logger<CodeReviewLoader>()

/**
 * Loads the text files under a scope directory, or an entry file and the project files it depends on: project content only (excluded folders are skipped by the index, VCS- and
 * IDE-ignored folders and those matching the scope's exclude patterns are pruned and counted), without binary, too large,
 * generated or minified files. Unchanged files of
 * the previous snapshot are reused without reading them again. Never modifies files.
 */
internal class CodeReviewLoader(
    private val project: Project,
    private val sandbox: ProjectSandbox = ProjectSandbox(project),
    /** Where loaded text is spilled; the heap keeps only metadata per file. */
    private val store: CodeTextStore = CodeTextSpill.store(project),
    /** What earlier loads learned about files, so an unchanged file on disk is not read again; null reads every file. */
    private val fileIndex: CodeFileIndex? = CodeFileIndexService.index(project),
    /** Files whose modification time can be trusted: those on disk. */
    private val indexable: (VirtualFile) -> Boolean = { it.isInLocalFileSystem },
) {
    /**
     * Lists the project-relative paths in [scope] using only the VFS and project index, without reading file contents,
     * checking generated-source filters, parsing symbols, or chunking.
     */
    suspend fun list(
        scope: CodeScope,
        limits: CodeLimits = CodeLimits(),
        progress: (String, Int, Int) -> Unit = { _, _, _ -> },
    ): CodeScopeListing =
        withContext(Dispatchers.Default) {
            progress(if (scope.entry) "Following entry-file dependencies…" else "Listing files in scope…", 0, 0)
            val start = start(scope)
            val found = if (scope.entry) dependencies(start, scope.exclusions) else enumerate(start, scope.exclusions)
            val paths = found.files.map { it.first }
            progress("Scope listed", paths.size, paths.size)
            CodeScopeListing(
                scope = scope,
                paths = if (scope.entry) paths.sorted() else paths,
                ignoredCount = found.ignored,
                excludedCount = found.excluded,
                limits = limits,
                dependencyPaths = if (scope.entry) found.files.mapTo(hashSetOf()) { it.second.path } else emptySet(),
            )
        }

    /**
     * Reads every eligible file in [scope]. There is no file-count or total-size cap. Files retain their captured text
     * in compressed form (see [CodeFile]); a file the [fileIndex] knows unchanged since an earlier load is not read until its
     * text is needed.
     */
    suspend fun load(
        scope: CodeScope,
        previous: CodeSnapshot?,
        limits: CodeLimits = CodeLimits(),
        progress: (String, Int, Int) -> Unit = { _, _, _ -> },
    ): CodeSnapshot =
        withContext(Dispatchers.Default) {
            progress(if (scope.entry) "Following entry-file dependencies…" else "Finding files in scope…", 0, 0)
            val start = start(scope)
            val found = if (scope.entry) dependencies(start, scope.exclusions) else enumerate(start, scope.exclusions)
            // Deferred readers capture the per-file limit as well as the chunking options.
            val reusable = previous?.takeIf { it.limits == limits }?.byPath.orEmpty()
            val files = mutableListOf<CodeFile>()
            val skipped = mutableListOf<SkippedFile>()
            for ((index, entry) in found.files.withIndex()) {
                currentCoroutineContext().ensureActive()
                val (path, file) = entry
                progress("Reading $path", index, found.files.size)
                when (val result = read(path, file, reusable[path], limits)) {
                    is LoadResult.Skipped -> skipped += SkippedFile(path, result.reason)
                    is LoadResult.Loaded -> files += result.file
                }
            }
            fileIndex?.let { withContext(Dispatchers.IO) { it.saveIfDue() } }
            progress("Code snapshot loaded", found.files.size, found.files.size)
            // Dependencies are read nearest first; the snapshot is in path order.
            CodeSnapshot(
                scope,
                files.sortedBy { it.path },
                skipped.sortedBy { it.path },
                found.ignored,
                limits,
                found.excluded,
            )
        }

    /** The existing, readable scope folder or entry file of [scope]. */
    private suspend fun start(scope: CodeScope): VirtualFile {
        val start =
            readAction { findCodeScopeFile(project, scope.absolutePath, directory = !scope.entry) }
                ?: throw IllegalArgumentException(
                    "The ${if (scope.entry) "file" else "folder"} ${scope.path.ifEmpty { "Project root" }} no longer exists.",
                )
        sandbox.locationDenial(start)?.let { throw IllegalArgumentException("${scope.path.ifEmpty { "Project root" }}: $it") }
        return start
    }

    /** [files] in the order they are read; [excluded] counts those excluded. */
    private class Found(
        val files: List<Pair<String, VirtualFile>>,
        val ignored: Int,
        val excluded: Int = 0,
    )

    /** The entry file and the project files it depends on, nearest first; excluded files are not followed. */
    private suspend fun dependencies(
        entry: VirtualFile,
        exclusions: CodeExclusions,
    ): Found {
        val roots = readAction { codeScopeRoots(project) }
        val walked = CodeDependencyWalker(project, sandbox).walk(entry) { exclusions.excludes(relativePath(roots, it)) }
        return Found(walked.files.map { relativePath(roots, it) to it }, 0, walked.excluded)
    }

    internal sealed interface LoadResult {
        class Loaded(
            val file: CodeFile,
        ) : LoadResult

        class Skipped(
            val reason: SkipReason,
        ) : LoadResult
    }

    /** Reads one [file] under the same eligibility rules as a scope: binary, too large, generated and minified files are skipped. */
    internal suspend fun loadFile(
        path: String,
        file: VirtualFile,
        limits: CodeLimits = CodeLimits(),
    ): LoadResult = withContext(Dispatchers.Default) { read(path, file, previous = null, limits) }

    /**
     * Collects content files under [directory] in project-relative path order. Each top-level folder is walked in its own
     * read action, so a write action restarts only part of a large tree. Excluded folders are pruned without walking them.
     */
    private suspend fun enumerate(
        directory: VirtualFile,
        exclusions: CodeExclusions,
    ): Found {
        val index = ProjectFileIndex.getInstance(project)
        val ignore = ProjectFileIgnore(project)
        val roots = readAction { codeScopeRoots(project) }
        // Files outside the project directory, through symlinks, or naming credentials are pruned like ignored ones.
        val withheld = sandbox.locationDenials()

        fun internal(file: VirtualFile) = ProjectDataPaths.isInternal(relativePath(roots, file))

        fun ignored(file: VirtualFile) =
            ignore.isIgnored(file) ||
                file.isDirectory &&
                file.name == PROJECT_STORE_FOLDER ||
                internal(file) ||
                withheld(file) != null

        // The index filter sees both a private directory and its descendants. Count the boundary once while still
        // rejecting every file under it.
        fun countsAsIgnored(file: VirtualFile): Boolean {
            if (!internal(file)) return true
            val parent = file.parent ?: return true
            return !internal(parent)
        }

        fun excluded(file: VirtualFile) = !exclusions.isEmpty && exclusions.matches(relativePath(roots, file), file.isDirectory)
        // A project root that is not content itself still holds content roots.
        val starts =
            readAction {
                if (index.isInContent(directory)) {
                    listOf(directory)
                } else {
                    ProjectRootManager
                        .getInstance(project)
                        .contentRoots
                        .filter { VfsUtilCore.isAncestor(directory, it, false) && withheld(it) == null }
                }
            }
        val files = mutableListOf<VirtualFile>()
        var ignoredCount = 0
        var excludedCount = 0
        for (start in starts) {
            currentCoroutineContext().ensureActive()
            if (start != directory && readAction { excluded(start) }) {
                excludedCount++
                continue
            }
            val (direct, folders, prunedTop) =
                readAction {
                    val direct = mutableListOf<VirtualFile>()
                    val folders = mutableListOf<VirtualFile>()
                    var pruned = 0
                    if (start.isValid) {
                        for (child in start.children) {
                            if (!index.isInContent(child)) continue
                            when {
                                ignored(child) -> if (countsAsIgnored(child)) pruned++
                                excluded(child) -> excludedCount++
                                child.isDirectory -> folders += child
                                else -> direct += child
                            }
                        }
                    }
                    Triple(direct, folders, pruned)
                }
            files += direct
            ignoredCount += prunedTop
            for (folder in folders) {
                currentCoroutineContext().ensureActive()
                val (part, pruned, left) =
                    readAction {
                        val part = mutableListOf<VirtualFile>()
                        var pruned = 0
                        var left = 0
                        if (folder.isValid) {
                            index.iterateContentUnderDirectory(folder, { file ->
                                ProgressManager.checkCanceled()
                                if (!file.isDirectory) part += file
                                true
                            }) { file ->
                                when {
                                    file == folder -> true
                                    ignored(file) -> {
                                        if (countsAsIgnored(file)) pruned++
                                        false
                                    }
                                    excluded(file) -> {
                                        left++
                                        false
                                    }
                                    else -> true
                                }
                            }
                        }
                        Triple(part, pruned, left)
                    }
                files += part
                ignoredCount += pruned
                excludedCount += left
            }
        }
        val sorted = files.distinctBy { it.path }.map { relativePath(roots, it) to it }.sortedBy { it.first }
        return Found(sorted, ignoredCount, excluded = excludedCount)
    }

    /** A [CodeFile], reused from [previous] when the file is unchanged, or the reason it is left out. */
    private suspend fun read(
        path: String,
        file: VirtualFile,
        previous: CodeFile?,
        limits: CodeLimits,
    ): LoadResult {
        // Walks check the VFS only; look at the real path on disk right before the text is used, reused or read.
        if (sandbox.locationDenial(file) != null) return LoadResult.Skipped(SkipReason.UNREADABLE)
        if (file.fileType.isBinary) return LoadResult.Skipped(SkipReason.BINARY)
        // Byte length bounds the characters of UTF-8 text from above; the decoded length is checked again below.
        if (file.length > limits.maxFileChars) return LoadResult.Skipped(SkipReason.TOO_LARGE)
        val manager = FileDocumentManager.getInstance()
        val (generated, unsaved) =
            readAction {
                if (!file.isValid) return@readAction null
                GeneratedSourcesFilter.isGeneratedSourceByAnyFilter(file, project) to
                    (if (manager.isFileModified(file)) manager.getCachedDocument(file)?.immutableCharSequence?.toString() else null)
            } ?: return LoadResult.Skipped(SkipReason.UNREADABLE)
        if (generated) return LoadResult.Skipped(SkipReason.GENERATED)
        val stamp = file.modificationStamp
        // Unsaved text cannot be reused by disk metadata after edits are discarded.
        val length = if (unsaved == null) file.length else -1L
        val fileTypeName = file.fileType.name
        val unchanged = previous?.takeIf { it.absolutePath == file.path && !it.invalidated }
        // Taken before reading, so a change while the file is read leaves facts that no longer match it.
        val modified = file.timeStamp
        // Modification times are meaningful only on disk; unsaved text is never indexed.
        val index = fileIndex?.takeIf { unsaved == null && indexable(file) }
        if (unsaved == null &&
            unchanged != null &&
            unchanged.stamp == stamp &&
            unchanged.length == length &&
            unchanged.fileTypeName == fileTypeName
        ) {
            if (unchanged.deferred) {
                index?.lookup(file.path, modified, length, fileTypeName, limits)
            } else {
                index?.put(file.path, facts(unchanged, modified), limits)
            }
            return LoadResult.Loaded(unchanged)
        }
        // A file the previous snapshot holds changed in this session; only a file new to it is looked up.
        if (previous == null && index != null) {
            index.lookup(file.path, modified, length, fileTypeName, limits)?.let { known ->
                indexed(known, path, file, stamp, limits, index)?.let { return it }
            }
        }
        val raw =
            unsaved ?: try {
                withContext(Dispatchers.IO) { sandbox.loadText(file) } ?: return LoadResult.Skipped(SkipReason.UNREADABLE)
            } catch (e: IOException) {
                LOG.warn("Could not read ${file.path}", e)
                index?.remove(file.path)
                return LoadResult.Skipped(SkipReason.UNREADABLE)
            }
        val text = StringUtil.convertLineSeparators(raw)
        val skip =
            when {
                text.length > limits.maxFileChars -> SkipReason.TOO_LARGE
                isMinified(text, limits.chunk) -> SkipReason.MINIFIED
                else -> null
            }
        if (skip != null) {
            index?.put(file.path, CodeFileFacts(path, modified, length, fileTypeName, skip), limits)
            return LoadResult.Skipped(skip)
        }
        val fingerprint = reviewFingerprint("code", path, text)
        // Same text: keep the parts and update whether the snapshot matches disk metadata.
        val loaded =
            if (unchanged != null && unchanged.fingerprint == fingerprint) {
                CodeFile(path, file.path, text, fingerprint, unchanged.chunks, stamp, length, null, store, fileTypeName).also { reused ->
                    // Counts depend on the parser, so a changed file type invalidates them.
                    if (unchanged.symbolsCounted && unchanged.fileTypeName == fileTypeName) reused.setSymbolCounts(unchanged.symbolCounts)
                }
            } else {
                // No PSI here: summaries and topics need only the text and its parts. Charts count symbols on demand.
                CodeFile(path, file.path, text, fingerprint, chunkSource(text, limits.chunk), stamp, length, null, store, fileTypeName)
            }
        index?.put(file.path, facts(loaded, modified), limits)
        return LoadResult.Loaded(loaded)
    }

    /**
     * The result [known] facts give for [file] at project-relative [path] without reading it, or null when they were taken
     * under another path, whose fingerprint differs.
     */
    private fun indexed(
        known: CodeFileFacts,
        path: String,
        file: VirtualFile,
        stamp: Long,
        limits: CodeLimits,
        index: CodeFileIndex,
    ): LoadResult? {
        if (known.path != path) return null
        known.skipped?.let { return LoadResult.Skipped(it) }
        val absolutePath = file.path
        return LoadResult.Loaded(
            CodeFile.deferred(
                path = path,
                absolutePath = absolutePath,
                fingerprint = known.fingerprint,
                chunks = known.chunks,
                stamp = stamp,
                length = known.length,
                fileTypeName = known.fileTypeName,
                lineCount = known.lineCount,
                textLength = known.textLength,
                utf8Size = known.utf8Size,
                store = store,
                onInvalidated = { index.remove(absolutePath, known) },
            ) { readDeferredText(file, absolutePath, limits.maxFileChars) },
        )
    }

    private fun readDeferredText(
        file: VirtualFile,
        absolutePath: String,
        maxFileChars: Int,
    ): String? {
        val vfsLength =
            readSynchronously {
                if (!file.isValid || file.isDirectory || file.path != absolutePath) return@readSynchronously null
                file.length.takeIf { it in 0..maxFileChars.toLong() }
            } ?: return null
        if (sandbox.locationDenial(file) != null) return null
        return try {
            // An external replacement can grow before the VFS sees it. Also cap the read if it grows after this check.
            val byteLength =
                if (file.fileSystem.protocol == LocalFileSystem.PROTOCOL) {
                    Files.size(file.toNioPathOrNull() ?: return null)
                } else {
                    vfsLength
                }
            if (byteLength > maxFileChars) return null
            if (readSynchronously { !file.isValid || file.path != absolutePath || file.fileType.isBinary }) return null
            // VfsUtilCore.loadText limits decoded characters, so bound the stream before decoding multibyte text.
            val bytes =
                file.inputStream.use { input ->
                    val data = input.readNBytes(byteLength.toInt())
                    if (input.read() != -1) return null
                    data
                }
            val text = String(bytes, file.charset)
            if (text.length > maxFileChars) null else StringUtil.convertLineSeparators(text)
        } catch (e: IOException) {
            LOG.warn("Could not read $absolutePath", e)
            null
        }
    }

    private fun facts(
        file: CodeFile,
        modified: Long,
    ) = CodeFileFacts(
        path = file.path,
        modified = modified,
        length = file.length,
        fileTypeName = file.fileTypeName.orEmpty(),
        fingerprint = file.fingerprint,
        lineCount = file.lineCount,
        textLength = file.textLength,
        utf8Size = file.utf8Size,
        chunks = file.chunks,
    )

    companion object {
        private const val PROJECT_STORE_FOLDER = ".idea"
    }
}

private fun relativePath(
    roots: List<VirtualFile>,
    file: VirtualFile,
): String = roots.firstNotNullOfOrNull { VfsUtilCore.getRelativePath(file, it) } ?: file.path

/**
 * The folder ([directory]) or file at [absolutePath] on disk or under a project root (tests use an in-memory file system).
 * Call in a read action.
 */
internal fun findCodeScopeFile(
    project: Project,
    absolutePath: String,
    directory: Boolean,
): VirtualFile? {
    val path = absolutePath.replace('\\', '/').let { if (it.length > 1) it.trimEnd('/') else it }
    LocalFileSystem
        .getInstance()
        .findFileByPath(path)
        ?.takeIf { it.isDirectory == directory }
        ?.let { return it }
    return codeScopeRoots(project)
        .firstNotNullOfOrNull { root ->
            when {
                path == root.path -> root
                path.startsWith(
                    root.path.trimEnd('/') + "/",
                ) -> root.findFileByRelativePath(path.removePrefix(root.path.trimEnd('/') + "/"))
                else -> null
            }
        }?.takeIf { it.isDirectory == directory }
}

/**
 * The scope of [file]: a folder, or an entry file whose dependencies are reviewed. Call in a read action. Throws
 * [IllegalArgumentException] with a message for the user when it is not a project folder or a project source file, or is
 * excluded, ignored, or withheld by the sandbox (outside the project directory, behind a symlink that leaves it, or credentials).
 */
internal fun codeScope(
    project: Project,
    file: VirtualFile,
    sandbox: ProjectSandbox = ProjectSandbox(project),
): CodeScope {
    require(file.isValid) { "${file.presentableUrl} no longer exists." }
    val index = ProjectFileIndex.getInstance(project)
    val path = codeScopeRoots(project).firstNotNullOfOrNull { VfsUtilCore.getRelativePath(file, it) }
    require(path != null) { "${file.presentableUrl} is not in the project." }
    val name = path.ifEmpty { "The project root" }
    require(!ProjectDataPaths.isInternal(path)) { "$name contains private Insight data." }
    val withheld = sandbox.locationDenial(file)
    require(withheld == null) { "$name: $withheld" }
    require(!index.isExcluded(file)) { "$name is excluded from the project." }
    if (!file.isDirectory) {
        require(index.isInContent(file)) { "$name is not part of the project's content." }
        require(!FileTypeRegistry.getInstance().isFileIgnored(file) && !ChangeListManager.getInstance(project).isIgnoredFile(file)) {
            "$name is ignored."
        }
        require(!file.fileType.isBinary) { "$name is a binary file." }
        return CodeScope(path, file.path, entry = true)
    }
    require(
        index.isInContent(file) ||
            ProjectRootManager.getInstance(project).contentRoots.any { VfsUtilCore.isAncestor(file, it, false) },
    ) {
        "$name is not part of the project's content."
    }
    return CodeScope(path, file.path)
}

/**
 * The scope of a project-relative or absolute [path] of a folder or an entry file, "" or "." for the project root. Call in a
 * read action. Throws [IllegalArgumentException] with a message for the user when it is not a project folder or file.
 */
internal fun codeScope(
    project: Project,
    path: String,
    sandbox: ProjectSandbox = ProjectSandbox(project),
): CodeScope {
    val trimmed = path.trim().replace('\\', '/')
    require("/../" !in "/$trimmed/") { "The path must not contain '..': $path" }
    val absolute = trimmed.startsWith("/") || Regex("^[A-Za-z]:/").containsMatchIn(trimmed)
    val file =
        if (absolute) {
            findCodeScopeFile(project, trimmed, directory = true) ?: findCodeScopeFile(project, trimmed, directory = false)
        } else {
            val clean = trimmed.trim('/').removePrefix("./").let { if (it == ".") "" else it }
            codeScopeRoots(project).firstNotNullOfOrNull { if (clean.isEmpty()) it else it.findFileByRelativePath(clean) }
        }
    require(file != null) { "There is no project folder or file at '${trimmed.ifEmpty { "." }}'." }
    return codeScope(project, file, sandbox)
}
