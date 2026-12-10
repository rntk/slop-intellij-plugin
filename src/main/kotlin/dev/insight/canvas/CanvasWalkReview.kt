package dev.insight.canvas

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.codereview.CodeFile
import dev.insight.codereview.CodeLimits
import dev.insight.codereview.CodeReviewLoader
import dev.insight.codereview.CodeScope
import dev.insight.codereview.CodeSnapshot
import dev.insight.codereview.SkipReason
import dev.insight.codereview.SkippedFile
import dev.insight.codereview.commonFolder
import dev.insight.core.ProjectPaths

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
    var totalChars = 0L
    for (path in paths) {
        val file = findFile(path)?.takeIf { it.isValid && !it.isDirectory }
        if (file == null) {
            skipped += SkippedFile(path, SkipReason.UNREADABLE)
            continue
        }
        if (!seen.add(file.path)) continue
        val reviewPath = ProjectPaths.relativeToRoots(file.path, roots)
        if (files.size >= limits.maxFiles || totalChars >= limits.maxTotalChars) {
            skipped += SkippedFile(reviewPath, SkipReason.LIMIT)
            continue
        }
        when (val result = loader.loadFile(reviewPath, file, limits)) {
            is CodeReviewLoader.LoadResult.Loaded -> {
                if (totalChars + result.file.text.length > limits.maxTotalChars) {
                    skipped += SkippedFile(reviewPath, SkipReason.LIMIT)
                } else {
                    files += result.file
                    totalChars += result.file.text.length
                }
            }
            is CodeReviewLoader.LoadResult.Skipped -> skipped += SkippedFile(reviewPath, result.reason)
        }
    }
    val scope = CodeScope(commonFolder(files.map { it.path }), "", walkPaths = paths.sorted())
    return CodeSnapshot(scope, files, skipped)
}
