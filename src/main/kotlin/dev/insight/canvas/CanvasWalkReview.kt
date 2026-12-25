package dev.insight.canvas

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.codereview.CodeReviewLoader
import dev.insight.core.ProjectPaths
import dev.insight.model.CodeFile
import dev.insight.model.CodeLimits
import dev.insight.model.CodeScope
import dev.insight.model.CodeSnapshot
import dev.insight.model.SkipReason
import dev.insight.model.SkippedFile
import dev.insight.model.commonFolder

/** Reads the current source of exactly the files visited on a Canvas walk. */
internal suspend fun loadCanvasWalk(
    project: Project,
    paths: List<String>,
    findFile: suspend (String) -> VirtualFile?,
): CodeSnapshot {
    val loader = CodeReviewLoader(project)
    val files = mutableListOf<CodeFile>()
    val skipped = mutableListOf<SkippedFile>()
    val seen = hashSetOf<String>()
    val limits = CodeLimits()
    val roots = ProjectPaths.rootPathsSuspending(project)
    for (path in paths) {
        val file = findFile(path)?.takeIf { it.isValid && !it.isDirectory }
        if (file == null) {
            skipped += SkippedFile(path, SkipReason.UNREADABLE)
            continue
        }
        if (!seen.add(file.path)) continue
        val reviewPath = ProjectPaths.relativeToRoots(file.path, roots)
        when (val result = loader.loadFile(reviewPath, file, limits)) {
            is CodeReviewLoader.LoadResult.Loaded -> files += result.file
            is CodeReviewLoader.LoadResult.Skipped -> skipped += SkippedFile(reviewPath, result.reason)
        }
    }
    val scope = CodeScope(commonFolder(files.map { it.path }), "", filePaths = paths.sorted())
    return CodeSnapshot(scope, files, skipped)
}
