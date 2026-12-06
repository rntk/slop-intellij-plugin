package dev.insight.context

import com.intellij.openapi.project.Project
import dev.insight.agent.SourceSide
import dev.insight.codereview.findCodeDirectorySummary
import dev.insight.codereview.findCodeFileSummary
import dev.insight.diff.REVIEW_CONTEXT_FILES
import dev.insight.diff.findDiffChangeSummary
import dev.insight.diff.findDiffFileSummary
import dev.insight.review.SummaryKind

/** Existing summaries available for the scopes shown in a context picker. */
internal interface ContextSummaryLookup {
    fun fileDiffSummary(path: String): String? = null

    fun changeSummary(files: List<String>): String? = null

    fun fileSummary(
        path: String,
        absolutePath: String?,
    ): String? = null

    fun directorySummary(
        path: String,
        absolutePath: String?,
    ): String? = null
}

/**
 * Inserts [ContextScopeKind.SUMMARY] scopes after each matching diff, change, file, or directory scope whenever
 * [lookup] provides non-blank summary prose.
 */
internal fun appendSummaryScopes(
    candidates: List<CodeContext>,
    lookup: ContextSummaryLookup,
): List<CodeContext> {
    if (candidates.isEmpty() || candidates.any { it.kind == ContextScopeKind.SUMMARY }) return candidates
    val hasFileDiff = candidates.any { it.kind == ContextScopeKind.FILE_DIFF }
    var added = false
    val enriched =
        buildList {
            for (scope in candidates) {
                add(scope)
                when (scope.kind) {
                    ContextScopeKind.FILE_DIFF -> {
                        val path = scope.path ?: continue
                        val summary = lookup.fileDiffSummary(path)?.takeIf { it.isNotBlank() } ?: continue
                        val name = path.substringAfterLast('/')
                        val label = if (name.isEmpty()) "Diff summary" else "Diff summary of $name"
                        add(
                            CodeContext(
                                ContextScopeKind.SUMMARY,
                                label,
                                path,
                                scope.absolutePath,
                                null,
                                scope.side,
                                capContext(summary),
                                isPatch = false,
                                files = scope.files,
                            ),
                        )
                        added = true
                    }
                    ContextScopeKind.CHANGE -> {
                        if (scope.files.isEmpty()) continue
                        val summary = lookup.changeSummary(scope.files)?.takeIf { it.isNotBlank() } ?: continue
                        add(
                            CodeContext(
                                ContextScopeKind.SUMMARY,
                                "Change summary",
                                null,
                                null,
                                null,
                                scope.side,
                                capContext(summary),
                                isPatch = false,
                                files = scope.files,
                            ),
                        )
                        added = true
                    }
                    ContextScopeKind.FILE -> {
                        val path = scope.path ?: continue
                        val name = path.substringAfterLast('/')
                        if (!hasFileDiff) {
                            val diffSummary = lookup.fileDiffSummary(path)?.takeIf { it.isNotBlank() }
                            if (diffSummary != null) {
                                val label = if (name.isEmpty()) "Diff summary" else "Diff summary of $name"
                                add(
                                    CodeContext(
                                        ContextScopeKind.SUMMARY,
                                        label,
                                        path,
                                        scope.absolutePath,
                                        null,
                                        scope.side,
                                        capContext(diffSummary),
                                        isPatch = false,
                                        files = scope.files,
                                    ),
                                )
                                added = true
                            }
                        }
                        if (scope.side != SourceSide.BEFORE) {
                            val fileSummary = lookup.fileSummary(path, scope.absolutePath)?.takeIf { it.isNotBlank() }
                            if (fileSummary != null) {
                                val label = if (name.isEmpty()) "File summary" else "Summary of $name"
                                add(
                                    CodeContext(
                                        ContextScopeKind.SUMMARY,
                                        label,
                                        path,
                                        scope.absolutePath,
                                        null,
                                        SourceSide.CURRENT,
                                        capContext(fileSummary),
                                        isPatch = false,
                                        files = scope.files,
                                    ),
                                )
                                added = true
                            }
                        }
                    }
                    ContextScopeKind.DIRECTORY -> {
                        val path = scope.path ?: continue
                        val dirSummary = lookup.directorySummary(path, scope.absolutePath)?.takeIf { it.isNotBlank() } ?: continue
                        val label = if (path.isEmpty()) "Directory summary" else "Summary of $path"
                        add(
                            CodeContext(
                                ContextScopeKind.SUMMARY,
                                label,
                                path,
                                scope.absolutePath,
                                null,
                                SourceSide.CURRENT,
                                capContext(dirSummary),
                                isPatch = false,
                                files = scope.files,
                            ),
                        )
                        added = true
                    }
                    else -> Unit
                }
            }
        }
    return if (added) enriched else candidates
}

/** Enriches [pick] with summary scopes from [lookup] while keeping the same default scope selected. */
internal fun withSummaryScopes(
    pick: ContextPick,
    lookup: ContextSummaryLookup,
): ContextPick {
    val enriched = appendSummaryScopes(pick.candidates, lookup)
    if (enriched === pick.candidates) return pick
    val selected = pick.candidates.getOrNull(pick.defaultIndex)
    val defaultIndex =
        selected?.let { target -> enriched.indexOfFirst { it === target }.takeIf { it >= 0 } }
            ?: defaultScopeIndex(enriched)
    return ContextPick(pick.origin, enriched, pick.data, defaultIndex)
}

/** Looks up existing summaries from the owning review first, then from open Code or Diff Review tabs. */
internal fun projectSummaryLookup(
    project: Project,
    candidates: List<CodeContext>,
    data: ContextData,
): ContextSummaryLookup {
    val reviewFile = data[ContextKeys.REVIEW_FILE]
    val editorDiff = data[EDITOR_DIFF_SUMMARY]
    val summaryActions =
        data[ContextKeys.SUMMARY_GENERATION]?.takeIf { actions ->
            reviewFile == null || actions.matchesDiff(reviewFile)
        }
    val isDiffContext = reviewFile != null || editorDiff != null || candidates.any { it.kind == ContextScopeKind.FILE_DIFF }
    val contextFiles = data[REVIEW_CONTEXT_FILES] ?: listOfNotNull(reviewFile)
    val sourceText =
        if (reviewFile == null) {
            data[SUMMARY_SOURCE_TEXT]
        } else {
            reviewFile.after.takeUnless { reviewFile.status == "deleted" }
        }
    return object : ContextSummaryLookup {
        override fun fileDiffSummary(path: String): String? {
            if (isDiffContext) {
                summaryActions
                    ?.summary
                    ?.invoke(path, SummaryKind.FILE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
            if (reviewFile != null && (reviewFile.path == path || reviewFile.previousPath == path)) {
                findDiffFileSummary(project, reviewFile)?.let { return it }
            }
            if (editorDiff != null) {
                findDiffFileSummary(project, editorDiff::matches)?.let { return it }
            }
            return null
        }

        override fun changeSummary(files: List<String>): String? {
            if (contextFiles.isNotEmpty() && contextFiles.map { it.path }.toSet() == files.toSet()) {
                summaryActions
                    ?.rootSummary
                    ?.invoke(contextFiles)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
                findDiffChangeSummary(project, contextFiles)?.let { return it }
            }
            return null
        }

        override fun fileSummary(
            path: String,
            absolutePath: String?,
        ): String? {
            if (isDiffContext && sourceText == null) return null
            if (!isDiffContext) {
                summaryActions
                    ?.summary
                    ?.invoke(path, SummaryKind.FILE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
            return findCodeFileSummary(project, path, absolutePath, sourceText)
        }

        override fun directorySummary(
            path: String,
            absolutePath: String?,
        ): String? {
            summaryActions
                ?.summary
                ?.invoke(path, SummaryKind.DIRECTORY)
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
            return findCodeDirectorySummary(project, path, absolutePath)
        }
    }
}
