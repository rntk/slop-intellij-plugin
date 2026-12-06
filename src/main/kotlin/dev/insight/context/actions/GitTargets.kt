package dev.insight.context.actions

import dev.insight.context.CodeContext
import dev.insight.context.ContextScopeKind
import dev.insight.context.LinkedFile
import dev.insight.diff.ReviewFile

/**
 * A whole file or directory a Git action stages or commits: [path] is project-relative, [absolutePath] the path on disk when the host
 * knows it, and [previousAbsolutePath] the old location of a renamed file, so the rename is recorded rather than only its new side.
 */
internal data class GitTarget(val path: String, val absolutePath: String?, val previousAbsolutePath: String? = null)

/** Scopes that stand for whole files; staging part of a file from a hunk, line or symbol scope is not offered. */
private val WHOLE_FILE_KINDS = setOf(
    ContextScopeKind.FILE, ContextScopeKind.FILE_DIFF, ContextScopeKind.DIRECTORY, ContextScopeKind.CHANGE, ContextScopeKind.SUMMARY,
)

/**
 * The files Git actions act on for [context]: every path of a multi-file scope (a topic, group, directory or whole change), or its
 * single file. Absolute paths come from the host's [linked] files and captured [reviewFiles]; empty for a scope of part of a file.
 */
internal fun gitTargets(context: CodeContext, linked: List<LinkedFile>, reviewFiles: List<ReviewFile>): List<GitTarget> {
    if (context.kind !in WHOLE_FILE_KINDS) return emptyList()
    val paths = context.files.ifEmpty { listOfNotNull(context.path) }.distinct()
    val linkedByPath = linked.associateBy { it.path }
    return paths.map { path ->
        // The before side of a rename names the old path; stage the file under both names.
        val review = reviewFiles.firstOrNull { it.path == path } ?: reviewFiles.firstOrNull { it.previousPath == path }
        val absolutePath = review?.absolutePath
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
internal fun gitTargetList(targets: List<GitTarget>, limit: Int = 15): String = buildString {
    targets.take(limit).forEach { append("  ").append(it.path).append('\n') }
    if (targets.size > limit) append("  … and ").append(targets.size - limit).append(" more\n")
}
