package dev.insight.codereview

import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.agent.findSourceFile
import dev.insight.core.ProjectPaths
import dev.insight.core.withPhaseProgress
import dev.insight.model.CodeScope
import dev.insight.model.CodeScopeListing
import dev.insight.model.CodeSnapshot

/** Reads the files of a scope for [CodeScopeLoading]. */
internal interface CodeScopeReader {
    /**
     * Lists the paths in [scope] using only the VFS/index: no file contents are read, parsed, or chunked. [known] is the
     * active review's source, whose absolute paths are reused.
     */
    suspend fun list(
        scope: CodeScope,
        known: CodeSnapshot?,
    ): CodeScopeListing

    /** Reads [scope] in full, reusing the unchanged files of [previous]; [showProgress] shows it as a background task. */
    suspend fun load(
        scope: CodeScope,
        previous: CodeSnapshot?,
        showProgress: Boolean,
    ): CodeSnapshot
}

/** Reads a scope from [project]: a folder or an entry file and its dependencies, or a fixed list of files. */
internal class ProjectCodeScopeReader(
    private val project: Project,
) : CodeScopeReader {
    override suspend fun list(
        scope: CodeScope,
        known: CodeSnapshot?,
    ): CodeScopeListing =
        withBackgroundProgress(project, "Listing code scope: ${scope.displayName}") {
            withPhaseProgress("Listing code scope…", "files") { onProgress ->
                scope.filePaths?.let { listFiles(scope, it, known) } ?: CodeReviewLoader(project).list(scope, progress = onProgress)
            }
        }

    private suspend fun listFiles(
        scope: CodeScope,
        paths: List<String>,
        known: CodeSnapshot?,
    ): CodeScopeListing {
        val (excluded, kept) = paths.partition { scope.exclusions.excludes(it) }
        // The files' absolute paths, so changes to them refresh the listing (see CodeScopeWatch).
        val knownPaths = known?.files.orEmpty().associate { it.path to it.absolutePath }
        val absolute =
            kept.mapNotNullTo(hashSetOf()) { path ->
                knownPaths[path] ?: readAction {
                    (findSourceFile(project, path, null) ?: ProjectPaths.find(project, path))?.takeIf { it.isValid }?.path
                }
            }
        return CodeScopeListing(scope = scope, paths = kept.sorted(), excludedCount = excluded.size, dependencyPaths = absolute)
    }

    override suspend fun load(
        scope: CodeScope,
        previous: CodeSnapshot?,
        showProgress: Boolean,
    ): CodeSnapshot {
        if (!showProgress) return read(scope, previous) { _, _, _ -> }
        return withBackgroundProgress(project, "Loading code review: ${scope.displayName}") {
            withPhaseProgress("Loading code review…", "files") { onProgress -> read(scope, previous, onProgress) }
        }
    }

    private suspend fun read(
        scope: CodeScope,
        previous: CodeSnapshot?,
        progress: (String, Int, Int) -> Unit,
    ): CodeSnapshot =
        scope.filePaths?.let { paths ->
            val known = previous?.files.orEmpty().associate { it.path to it.absolutePath }
            // The scope keeps every path, so removing a pattern brings its files back.
            val (excluded, kept) = paths.partition { scope.exclusions.excludes(it) }
            loadFilesSnapshot(project, kept, scope.label, known).copy(scope = scope, excludedCount = excluded.size)
        } ?: CodeReviewLoader(project).load(scope, previous, progress = progress)
}
