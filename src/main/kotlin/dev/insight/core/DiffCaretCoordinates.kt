package dev.insight.core

import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.openapi.editor.Editor

/**
 * A caret of a diff editor in source coordinates: [side] indexes the request's contents (0 before, 1 after) and [line]
 * is 0-based in that content. [side] is -1 when the editor shows none of the contents (or a unified viewer is still
 * computing); [line] is -1 then, and also for a unified line that has no position on [side]. [isUnified] tells a unified
 * (one-editor) viewer from a side-by-side one.
 */
data class DiffCaretCoordinates(
    val side: Int,
    val line: Int,
    val isUnified: Boolean,
)

/**
 * Maps 0-based [editorLine] of [editor], shown by [viewer] (the event's `DiffDataKeys.DIFF_VIEWER`, if any) for
 * [request], to [DiffCaretCoordinates]. EDT only.
 */
fun resolveDiffCaret(
    viewer: Any?,
    request: ContentDiffRequest,
    editor: Editor,
    editorLine: Int,
): DiffCaretCoordinates {
    if (viewer is UnifiedDiffViewer) {
        if (!viewer.isContentGood) return DiffCaretCoordinates(-1, -1, isUnified = true)
        val side = viewer.transferLineFromOneside(editorLine).second
        return DiffCaretCoordinates(side.index, viewer.transferLineFromOnesideStrict(side, editorLine), isUnified = true)
    }
    val side = request.contents.indexOfFirst { (it as? DocumentContent)?.document === editor.document }
    return DiffCaretCoordinates(side, if (side >= 0) editorLine else -1, isUnified = false)
}

/** Captures the current selection as contiguous, 1-based source lines on the caret's [side]. EDT only. */
internal fun captureDiffSelection(
    viewer: Any?,
    request: ContentDiffRequest,
    editor: Editor,
    side: Int,
): IntRange? {
    val caret = editor.caretModel.currentCaret
    if (side < 0 || !caret.hasSelection()) return null
    val document = editor.document
    val start = document.getLineNumber(caret.selectionStart)
    val end = document.getLineNumber(caret.selectionEnd - 1)
    val first = resolveDiffCaret(viewer, request, editor, start)
    val last = resolveDiffCaret(viewer, request, editor, end)
    if (first.side != side || last.side != side || first.line < 0 || last.line - first.line != end - start) return null
    return (first.line + 1)..(last.line + 1)
}
