package dev.insight.diff

import com.intellij.openapi.project.Project
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKey
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.changeScope
import dev.insight.context.directoryScope
import dev.insight.context.reviewDiffPick
import dev.insight.model.ReviewFile
import dev.insight.review.WallLine
import dev.insight.review.WordScope
import dev.insight.review.reviewWordTokens
import dev.insight.review.ui.putReviewSources

/*
 * Context picks for the Diff Metrics page (word charts, overview, moves, metrics table, complexity chart). The builders here are
 * plain functions of review files, so they run off the EDT under the picker's read action and are testable without Swing.
 */

/** A 1-based [line] on [side] of a file's diff. */
internal data class FileLocation(
    val side: SourceSide,
    val line: Int,
)

/** The side a whole-file pick starts on: the file as changed, or as it was when the change deleted it. */
internal fun ReviewFile.pickSide(): SourceSide = if (after == null) SourceSide.BEFORE else SourceSide.AFTER

/**
 * The first line of [file] whose diff adds or removes [word]: the first added line when the word is mostly added, else the first
 * removed one, falling back to the other side. Null when no changed line holds the word as a whole token (a construct that is not a
 * word, or a word of another file).
 */
internal fun firstWordLocation(
    file: ReviewFile,
    word: WordChange,
): FileLocation? {
    var added: FileLocation? = null
    var removed: FileLocation? = null
    for (row in wallLines(file.patch)) {
        if (added != null && removed != null) break
        when (row.kind) {
            WallLine.Kind.ADDED ->
                if (added == null && row.new != null && row.holds(word.word)) added = FileLocation(SourceSide.AFTER, row.new)
            WallLine.Kind.REMOVED ->
                if (removed == null && row.old != null && row.holds(word.word)) removed = FileLocation(SourceSide.BEFORE, row.old)
            else -> {}
        }
    }
    return if (word.added >= word.removed) added ?: removed else removed ?: added
}

/** Whether a changed row (its first character is the +/- marker) holds [word] as a whole token. */
private fun WallLine.holds(word: String): Boolean = reviewWordTokens(text, startIndex = 1).any { it == word }

/** The same pick with its whole-change scope named [label], such as `Files changing "word"`. */
internal fun ContextPick.withChangeLabel(label: String): ContextPick =
    ContextPick(
        origin,
        candidates.map { if (it.kind == ContextScopeKind.CHANGE) it.copy(label = label) else it },
        data,
        defaultIndex,
    )

/**
 * Hands the picker the open review's actions (destinations, summaries, wall, canvas and walkthrough) for [files], when [session]
 * covers them. An action on a context of one of the files runs for that file, so a pick of several files (a move's two sides, the
 * files of a word) opens each in its own place; whole-change and directory contexts act on all files they list.
 */
internal fun addMetricsPickerActions(
    data: ContextData,
    session: ReviewDiffSession?,
    files: List<ReviewFile>,
    lineOf: (ReviewFile) -> Int? = { null },
) {
    if (session == null) return
    val perFile =
        files.filter(session::contains).map { file ->
            file to ContextData().also { session.addPickerActions(it, file, lineOf(file)) }
        }
    val first = perFile.firstOrNull()?.second ?: return
    first[ContextKeys.REVIEW_DESTINATIONS]?.let { data.put(ContextKeys.REVIEW_DESTINATIONS, it) }
    first[ContextKeys.SUMMARY_GENERATION]?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }

    fun route(key: ContextKey<(CodeContext) -> Unit>) {
        if (perFile.none { key in it.second }) return
        data.put(key) { context ->
            val own = perFile.firstOrNull { it.first.path == context.path }?.second?.get(key)
            val action = own ?: perFile.firstNotNullOfOrNull { it.second[key] }
            // The session opens a directory like a change: every file the context lists.
            action?.invoke(if (context.kind == ContextScopeKind.DIRECTORY) context.copy(kind = ContextScopeKind.CHANGE) else context)
        }
    }
    route(ContextKeys.OPEN_ON_DIFFS_WALL)
    route(ContextKeys.OPEN_ON_CANVAS)
    route(ContextKeys.WALK_SCOPE)
}

/**
 * The picker's scopes for the diff of [files]: the first file at its [location] (a line to anchor on), and when several files
 * qualify, their whole change, named [changeLabel] when given.
 */
internal fun metricFilesPick(
    project: Project,
    files: List<ReviewFile>,
    session: ReviewDiffSession?,
    changeLabel: String? = null,
    location: (ReviewFile) -> FileLocation? = { null },
): ContextPick? {
    val first = files.firstOrNull() ?: return null
    val at = location(first)
    val data = ContextData()
    addMetricsPickerActions(data, session, files) { location(it)?.line }
    val pick = reviewDiffPick(project, ContextOrigin.OTHER, first, at?.line, at?.side ?: first.pickSide(), files, data)
    return if (changeLabel != null && files.size > 1) pick.withChangeLabel(changeLabel) else pick
}

/** The files of a changed word: the first of them at the word's first changed line, and their change. */
internal fun wordContextPick(
    project: Project,
    word: WordChange,
    files: List<ReviewFile>,
    session: ReviewDiffSession?,
): ContextPick? = metricFilesPick(project, files, session, "Files changing “${word.word}”") { firstWordLocation(it, word) }

/**
 * What a chart limited to [scope] covers: a directory as a directory, one file as its diff, all files (or a scope that holds
 * several) as one change. [files] are the review's files inside the scope.
 */
internal fun scopeContextPick(
    project: Project,
    scope: WordScope,
    files: List<ReviewFile>,
    session: ReviewDiffSession?,
): ContextPick? {
    if (files.isEmpty()) return null
    val directory = scope.directory && scope.path.isNotEmpty()
    if (files.size == 1 && !directory) return metricFilesPick(project, files, session)
    val data = ContextData()
    putReviewSources(data, files)
    addMetricsPickerActions(data, session, files)
    val scopes = if (directory) listOf(directoryScope(scope.path, files)) else listOf(changeScope(files, SourceSide.AFTER))
    return ContextPick(ContextOrigin.OTHER, scopes, data)
}

/**
 * A moved block: the destination at the block's added lines (selected), and the source at the lines it left, both with their
 * enclosing declarations, hunks and files. Without a [block], or without a [target] (a file's code that stayed or went nowhere), the
 * [source] file alone.
 */
internal fun movePick(
    project: Project,
    source: ReviewFile,
    target: ReviewFile?,
    block: MovedBlock?,
    session: ReviewDiffSession?,
): ContextPick? {
    if (target == null || block == null) return metricFilesPick(project, listOf(source), session)
    val files = listOf(target, source)
    val data = ContextData()
    addMetricsPickerActions(data, session, files) { file -> if (file.path == target.path) block.toLines.first else block.fromLines.first }
    val arrived =
        reviewDiffPick(project, ContextOrigin.OTHER, target, block.toLines.first, SourceSide.AFTER, files, data, block.toLines)
    val left =
        reviewDiffPick(project, ContextOrigin.OTHER, source, block.fromLines.first, SourceSide.BEFORE, null, ContextData(), block.fromLines)
    // The source's own whole-change scope would repeat the destination's, which already covers both files.
    val candidates = arrived.candidates + left.candidates.filter { it.kind != ContextScopeKind.CHANGE }
    return ContextPick(ContextOrigin.OTHER, candidates, data, arrived.defaultIndex)
}

/** The block of [blocks] that carried the most lines: the one a click on a whole move stands for. */
internal fun largestBlock(blocks: List<MovedBlock>): MovedBlock? = blocks.maxByOrNull { it.lines }
