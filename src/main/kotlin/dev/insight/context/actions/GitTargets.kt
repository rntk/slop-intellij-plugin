package dev.insight.context.actions

import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.context.LinkedFile
import dev.insight.context.REVIEW_CONTEXT_FILES
import dev.insight.model.ReviewFile

/**
 * A whole file or directory a Git action stages or commits: [path] is project-relative, [absolutePath] the path on disk when the host
 * knows it, and [previousAbsolutePath] the old location of a renamed file, so the rename is recorded rather than only its new side.
 */
internal data class GitTarget(
    val path: String,
    val absolutePath: String?,
    val previousAbsolutePath: String? = null,
)

/** Scopes that stand for whole files; staging part of a file from a hunk, line or symbol scope is not offered. */
private val WHOLE_FILE_KINDS =
    setOf(
        ContextScopeKind.FILE,
        ContextScopeKind.FILE_DIFF,
        ContextScopeKind.DIRECTORY,
        ContextScopeKind.CHANGE,
        ContextScopeKind.SUMMARY,
    )

/**
 * Whether Git actions apply to [context] without resolving its files, so it is cheap enough for a menu check on the EDT: a whole-file
 * scope with at least one path, captured from the working tree. [reviewFile] is the captured diff file, if any; all files of one
 * review share its comparison, and a comparison of two revisions does not show the checkout that Git would stage.
 */
internal fun canTargetGit(
    context: CodeContext,
    reviewFile: ReviewFile?,
): Boolean = context.kind in WHOLE_FILE_KINDS && (context.files.isNotEmpty() || context.path != null) && reviewFile?.workingTree != false

/**
 * The files Git actions act on for [context]: every path of a multi-file scope (a topic, group, directory or whole change), or its
 * single file. Absolute paths come from the host's [linked] files and captured [reviewFiles]; empty for a scope of part of a file or
 * for a comparison of two revisions.
 */
internal fun gitTargets(
    context: CodeContext,
    linked: List<LinkedFile>,
    reviewFiles: List<ReviewFile>,
): List<GitTarget> {
    if (!canTargetGit(context, reviewFiles.firstOrNull()) || reviewFiles.any { !it.workingTree }) return emptyList()
    val paths = context.files.ifEmpty { listOfNotNull(context.path) }.distinct()
    val linkedByPath = linked.associateBy { it.path }
    val reviewByPath = reviewFiles.associateBy { it.path }
    val reviewByPreviousPath = reviewFiles.filter { it.previousPath != null }.associateBy { it.previousPath }
    return paths
        .map { path ->
            // The before side of a rename names the old path; stage the file under both names.
            val review = reviewByPath[path] ?: reviewByPreviousPath[path]
            val absolutePath =
                review?.absolutePath
                    ?: linkedByPath[path]?.absolutePath
                    ?: context.absolutePath?.takeIf { context.path == path }
            GitTarget(review?.path ?: path, absolutePath, review?.let(::previousAbsolutePath))
        }.distinct()
}

/** The old absolute path of a renamed [file], derived from its new absolute path; null when it was not renamed. */
private fun previousAbsolutePath(file: ReviewFile): String? {
    val previous = file.previousPath?.takeIf { it != file.path } ?: return null
    if (!file.absolutePath.endsWith(file.path)) return null
    return file.absolutePath.removeSuffix(file.path) + previous
}

/** The first [limit] paths of [targets] as a list for a dialog, with a count of the rest. */
internal fun gitTargetList(
    targets: List<GitTarget>,
    limit: Int = 15,
): String =
    buildString {
        targets.take(limit).forEach { append("  ").append(it.path).append('\n') }
        if (targets.size > limit) append("  … and ").append(targets.size - limit).append(" more\n")
    }

/** [canTargetGit] for a pick's [data]: the captured diff, or the first of the captured review files, decides the comparison. */
internal fun canTargetGit(
    context: CodeContext,
    data: ContextData,
): Boolean = canTargetGit(context, data[ContextKeys.REVIEW_FILE] ?: data[REVIEW_CONTEXT_FILES]?.firstOrNull())

/** [gitTargets] for a pick's [data], from its linked files and captured review files. */
internal fun gitTargets(
    context: CodeContext,
    data: ContextData,
): List<GitTarget> =
    gitTargets(
        context,
        data[ContextKeys.LINKED_FILES].orEmpty(),
        data[REVIEW_CONTEXT_FILES] ?: listOfNotNull(data[ContextKeys.REVIEW_FILE]),
    )
