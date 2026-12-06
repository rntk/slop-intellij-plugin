package dev.insight.diff

import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.Key
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKey
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.hunkAt
import dev.insight.core.resolveDiffCaret
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation

/** Only our captured comparisons participate; other IDE diffs keep their usual menus. */
internal class ReviewDiffNavigationGroup : ActionGroup() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.getData(DiffDataKeys.DIFF_REQUEST)?.getUserData(REVIEW_DIFF_FILE) != null
    }

    override fun getChildren(e: AnActionEvent?): Array<AnAction> =
        if (e == null) emptyArray() else ReviewCodeNavigation.actions(e.project, ::reviewDiffLocation).toTypedArray()
}

internal val REVIEW_DIFF_FILE = Key.create<ReviewFile>("insight.review.diff.source")

/** Resolve the current tab state when the picker opens, even for cached or already-open diff viewers. */
internal val REVIEW_DIFF_SESSION = Key.create<() -> ReviewDiffSession?>("insight.review.diff.session")

/** The 1-based lines, before side then after side, that [ReviewDiffHighlighter] highlights once the diff viewer exists. */
internal val REVIEW_DIFF_HIGHLIGHTS = Key.create<List<List<Int>>>("insight.review.diff.highlights")

internal val REVIEW_CONTEXT_FILES = ContextKey<List<ReviewFile>>("reviewContextFiles")
internal val REVIEW_CONTEXT_SESSION = ContextKey<() -> ReviewDiffSession?>("reviewContextSession")

internal class ReviewDiffSession(
    val files: List<ReviewFile>,
    private val openWall: (List<ReviewFile>, String) -> Unit,
    val destinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    private val summaryActions: ContextSummaryActions? = null,
    private val openCanvas: ((ReviewFile, Int?) -> Unit)? = null,
    private val revealOnWall: ((ReviewFile, CodeContext) -> Unit)? = null,
    /** Starts or shows a walkthrough scoped to a picked context of a file; null leaves the picker without it. */
    val walkScope: ((ReviewFile, CodeContext) -> Unit)? = null,
) {
    fun contains(file: ReviewFile): Boolean = files.any { it.path == file.path && it.fingerprint == file.fingerprint }

    fun summaryActionsFor(file: ReviewFile): ContextSummaryActions? = summaryActions?.takeIf { contains(file) }

    fun addPickerActions(
        data: ContextData,
        file: ReviewFile,
        line: Int?,
    ) {
        if (!contains(file)) return
        if (destinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, destinations)
        if (ContextKeys.SUMMARY_GENERATION !in data) summaryActionsFor(file)?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context -> openContext(file, context) }
        walkScope?.let { walk -> data.put(ContextKeys.WALK_SCOPE) { context -> walk(file, context) } }
        if (openCanvas != null && file.status != "deleted" && file.after != null) {
            data.put(ContextKeys.OPEN_ON_CANVAS) { context ->
                val anchor = context.lines?.first ?: line
                val afterLine =
                    if (anchor != null && context.side == SourceSide.BEFORE) {
                        wallLines(file.patch).firstOrNull { it.old == anchor }?.new
                            ?: hunkAt(file.patch, anchor, SourceSide.BEFORE)?.after?.first
                    } else {
                        anchor
                    }
                openCanvas(file, afterLine)
            }
        }
    }

    fun openContext(
        file: ReviewFile,
        context: CodeContext,
    ) {
        val paths = if (context.kind == ContextScopeKind.CHANGE) context.files.toSet() else setOf(file.path)
        val selected = files.filter { it.path in paths }
        if (selected.isEmpty()) return
        openWall(selected, context.label)
        if (context.kind != ContextScopeKind.CHANGE) revealOnWall?.invoke(file, context)
    }
}

/**
 * The caret of an IDE diff viewer showing a captured [file]: [side] (0 before, 1 after) and the 0-based [line] and [column] in that
 * side's source, or null for both when the caret has no source coordinates (a patch shown as plain text, a line of the other side).
 */
internal class ReviewDiffCaret(
    val file: ReviewFile,
    val editor: Editor,
    val side: Int?,
    val line: Int?,
    val column: Int,
)

/** Where the caret of the captured diff in [e] is, or null when [e] is not a captured diff with an editor. */
internal fun reviewDiffCaret(e: AnActionEvent): ReviewDiffCaret? {
    val request = e.getData(DiffDataKeys.DIFF_REQUEST) as? ContentDiffRequest ?: return null
    val file = request.getUserData(REVIEW_DIFF_FILE) ?: return null
    val editor = e.getData(CommonDataKeys.EDITOR) ?: e.getData(DiffDataKeys.CURRENT_EDITOR) ?: return null
    val position = editor.caretModel.logicalPosition
    val column = editor.caretModel.offset - editor.document.getLineStartOffset(position.line)
    // The fallback request shows a patch as plain text, with no source coordinates.
    if (file.before == null || file.after == null) return ReviewDiffCaret(file, editor, null, null, column)
    val viewer = e.getData(DiffDataKeys.DIFF_VIEWER)
    val coords = resolveDiffCaret(viewer, request, editor, position.line)
    val side = coords.side
    val line = coords.line
    if (side !in 0..1 || line < 0) return ReviewDiffCaret(file, editor, null, null, column)
    return ReviewDiffCaret(file, editor, side, line, column)
}

internal fun reviewDiffLocation(e: AnActionEvent): ReviewCodeLocation? {
    val caret = reviewDiffCaret(e) ?: return null
    return reviewDiffLocation(caret)
}

internal fun reviewDiffLocation(caret: ReviewDiffCaret): ReviewCodeLocation? {
    val side = caret.side ?: return null
    val line = caret.line ?: return null
    val file = caret.file
    return ReviewCodeLocation(
        if (side == 0) file.previousPath ?: file.path else file.path,
        (if (side == 0) file.before else file.after) ?: return null,
        line + 1,
        caret.column,
        absolutePath = if (side == 0 && file.previousPath != null) null else file.absolutePath,
        side = if (side == 0) SourceSide.BEFORE else SourceSide.AFTER,
        reviewFile = file,
    )
}
