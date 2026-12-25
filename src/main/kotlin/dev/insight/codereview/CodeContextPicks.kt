package dev.insight.codereview

import com.intellij.openapi.project.Project
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.capturedSourcePick
import dev.insight.context.reviewFilesPreview
import dev.insight.diff.Metric
import dev.insight.diff.SemanticChanges
import dev.insight.model.CodeFile
import dev.insight.review.ui.putReviewSources
import dev.insight.review.ui.putReviewWallOpeners
import dev.insight.review.ui.singleFilePickerScopes

/** What the code review's canvas cards need to open the Context picker for files of the review scope. */
internal class CodeContextHost(
    val project: Project,
    /** The files of the scope, read on the EDT when a menu opens. */
    val sources: () -> List<CodeFile>,
    val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    val summaryActions: ContextSummaryActions? = null,
    val openOnWall: ((List<CodeFile>, String) -> Unit)? = null,
)

/**
 * The files with a positive current-state [metric], largest value first, then by path. Files the metrics skipped are left out.
 */
internal fun metricFiles(
    changes: SemanticChanges,
    metric: Metric,
): List<Pair<String, Int>> =
    changes.files
        .filter { it.skipped == null }
        .mapNotNull { file ->
            val value = file.after?.get(metric)?.takeIf { it > 0 } ?: return@mapNotNull null
            file.path to value
        }.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

/** The scope's files named by [paths], in that order, without repeats; paths outside the scope are ignored. */
internal fun filesByPath(
    sources: List<CodeFile>,
    paths: List<String>,
): List<CodeFile> {
    val byPath = sources.associateBy { it.path }
    return paths.distinct().mapNotNull(byPath::get)
}

/**
 * The picker's scopes for [files] of the code review: one file with its declarations around 1-based [line] (the whole file for
 * null), several files as a single scope labelled [label]. Null when no file is left.
 */
internal fun codeFilesContextPick(
    host: CodeContextHost,
    label: String,
    files: List<CodeFile>,
    line: Int? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = host.reviewDestinations(),
): ContextPick? {
    if (files.isEmpty()) return null
    val data = ContextData()
    if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)
    host.summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    val opener =
        host.openOnWall?.let { open ->
            { opened: List<dev.insight.model.ReviewSource>, title: String -> open(opened.filterIsInstance<CodeFile>(), title) }
        }
    putReviewWallOpeners(data, files, opener)
    val file = files.singleOrNull()
    if (file == null) {
        putReviewSources(data, files)
        val scope =
            CodeContext(
                ContextScopeKind.CHANGE,
                label,
                null,
                null,
                null,
                SourceSide.CURRENT,
                reviewFilesPreview(files),
                false,
                files = files.map { it.path },
            )
        return ContextPick(ContextOrigin.OTHER, listOf(scope), data)
    }
    val scopes =
        if (line != null) {
            capturedSourcePick(host.project, ContextOrigin.OTHER, file.path, file.absolutePath, file.text, line, data).candidates
        } else {
            singleFilePickerScopes(host.project, file, data)
        }
    return if (scopes.isEmpty()) null else ContextPick(ContextOrigin.OTHER, scopes, data)
}
