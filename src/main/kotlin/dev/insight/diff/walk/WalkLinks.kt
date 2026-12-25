package dev.insight.diff.walk

import dev.insight.core.SLASH_RUN
import dev.insight.linkedtext.ReportProjectIndex
import dev.insight.model.ReviewFile

/** A file path as links and hunks compare it: forward slashes, no `./` or surrounding slashes. */
private fun walkLinkPath(path: String): String =
    path
        .trim()
        .replace('\\', '/')
        .replace(SLASH_RUN, "/")
        .removePrefix("./")
        .trim('/')

/**
 * The changed file of [files] a link to [path] (at [absolutePath] when known) names: by absolute path first, then by its
 * current or previous path; null when the link leads outside the diff.
 */
internal fun walkLinkFile(
    files: List<ReviewFile>,
    path: String,
    absolutePath: String?,
): ReviewFile? {
    val abs = absolutePath?.takeIf { it.isNotBlank() }?.let(ReportProjectIndex::normalizeAbsPath)
    if (abs != null) {
        files.firstOrNull { it.absolutePath.isNotBlank() && ReportProjectIndex.normalizeAbsPath(it.absolutePath) == abs }?.let { return it }
    }
    val norm = walkLinkPath(path)
    return files.firstOrNull { walkLinkPath(it.path) == norm }
        ?: files.firstOrNull { it.previousPath?.let(::walkLinkPath) == norm }
}

/**
 * The hunk of [walkthrough] that a link to [file] at 1-based [lines] leads to. Without lines, the first of the file's hunks
 * in [preferred] (those already shown), else its first hunk. With lines, a hunk spanning them: on the new side for the
 * file's current path, on the old side for its previous path or a deleted file; a whole-file hunk spans every line. Null
 * when no hunk of the file spans the lines, as a hunk card shows only its own rows.
 */
internal fun walkLinkHunk(
    walkthrough: Walkthrough,
    file: ReviewFile,
    lines: IntRange?,
    oldSide: Boolean = false,
    preferred: Collection<String> = emptySet(),
): WalkHunk? {
    val hunks = walkthrough.hunks.filter { it.path == file.path }
    if (hunks.isEmpty()) return null
    if (lines == null || lines.isEmpty()) return hunks.firstOrNull { it.id in preferred } ?: hunks.first()
    hunks.firstOrNull { it.wholeFile }?.let { return it }
    val old = oldSide || file.status.equals("deleted", ignoreCase = true)
    val spanning =
        hunks.filter { hunk ->
            val span = if (old) hunk.oldLines else hunk.newLines
            !span.isEmpty() && lines.first <= span.last && lines.last >= span.first
        }
    return spanning.firstOrNull { it.id in preferred } ?: spanning.firstOrNull()
}

/**
 * The hunk a link to [path] at [lines] leads to among [files] of [walkthrough], or null when it leads outside the diff or
 * to lines no hunk shows. A link naming the file's previous path reads the old side.
 */
internal fun walkLinkHunk(
    walkthrough: Walkthrough,
    files: List<ReviewFile>,
    path: String,
    absolutePath: String?,
    lines: IntRange?,
    preferred: Collection<String> = emptySet(),
): WalkHunk? {
    val file = walkLinkFile(files, path, absolutePath) ?: return null
    val oldSide = walkLinkPath(file.path) != walkLinkPath(path) && file.previousPath?.let(::walkLinkPath) == walkLinkPath(path)
    return walkLinkHunk(walkthrough, file, lines, oldSide, preferred)
}
