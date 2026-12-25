package dev.insight.context

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import dev.insight.agent.SourceSide
import dev.insight.agent.findSourceFile
import dev.insight.core.ProjectPaths
import dev.insight.core.readSynchronously
import dev.insight.core.vcsHunkLines
import dev.insight.linkedtext.LinkContextPick
import dev.insight.model.ReviewFile
import java.awt.Component
import java.util.concurrent.Callable

/** Full source behind the picker scopes, whose previews may be truncated. */
internal val SUMMARY_SOURCE_TEXT = ContextKey<String>("summarySourceText")

/**
 * Looks up the complete source text a multi-file review pick captured, by project-relative path; exports prefer it to the
 * live file. A lookup rather than a map, so a pick reads (possibly spilled) texts only when an export needs them.
 */
internal val CAPTURED_SOURCES = ContextKey<(String) -> String?>("capturedSources")

private object ContextPickerPreparation

/** What a host hands the picker: the candidate scopes, the one to select first, and the host's extras. */
internal class ContextPick(
    val origin: ContextOrigin,
    val candidates: List<CodeContext>,
    val data: ContextData,
    val defaultIndex: Int = defaultScopeIndex(candidates),
) : LinkContextPick

/** Opens the picker for [pick] over [owner] at [at]; does nothing for an empty pick. */
internal fun showContextPicker(
    project: Project,
    pick: ContextPick,
    owner: Component,
    at: RelativePoint,
) {
    if (pick.candidates.isEmpty()) return
    val enriched = withSummaryScopes(pick, projectSummaryLookup(project, pick.candidates, pick.data))
    showContextPicker(project, enriched.candidates, enriched.defaultIndex, enriched.origin, enriched.data, owner, at)
}

/** Builds scopes from data captured by the host on the EDT and displays them while the owner is still showing. */
internal fun prepareContextPicker(
    project: Project,
    owner: Component,
    at: RelativePoint,
    prepare: () -> ContextPick?,
) {
    ReadAction
        .nonBlocking(Callable { prepare() })
        .expireWith(dev.insight.ui.projectDisposable(project))
        .coalesceBy(ContextPickerPreparation, owner)
        .finishOnUiThread(ModalityState.defaultModalityState()) { pick ->
            if (pick != null && owner.isShowing) showContextPicker(project, pick, owner, at)
        }.submit(AppExecutorUtil.getAppExecutorService())
}

/**
 * The declarations around 1-based [line] of [text], the captured text of the project file [path]. The file's PSI is used while the
 * file on disk still holds [text]; otherwise (a diff's before side, an edited file) [text] is parsed on its own. Takes a read action.
 */
internal fun symbolsForCapturedText(
    project: Project,
    path: String,
    absolutePath: String?,
    text: String,
    line: Int,
): List<SymbolSpan> =
    readSynchronously {
        if (DumbService.isDumb(project)) return@readSynchronously emptyList()
        val normalized = StringUtil.convertLineSeparators(text)
        val onDisk =
            findSourceFile(project, path, absolutePath)
                ?.let { PsiManager.getInstance(project).findFile(it) }
                ?.takeIf { it.text == normalized }
        if (onDisk != null) enclosingSymbols(onDisk, lineOffset(normalized, line)) else symbolsInText(project, path, normalized, line)
    }

/**
 * The picker's scopes for a captured diff of [file] at 1-based [line] of [side] (null for none), with the whole change when
 * [allFiles] holds several files. A side without text has no symbols.
 */
internal fun reviewDiffPick(
    project: Project,
    origin: ContextOrigin,
    file: ReviewFile,
    line: Int?,
    side: SourceSide,
    allFiles: List<ReviewFile>?,
    data: ContextData = ContextData(),
    selection: IntRange? = null,
): ContextPick {
    val text = if (side == SourceSide.BEFORE) file.before else file.after
    val symbols =
        if (line != null && text != null) {
            val path = if (side == SourceSide.BEFORE) file.previousPath ?: file.path else file.path
            val disk = if (side == SourceSide.BEFORE && file.previousPath != null) null else file.absolutePath
            symbolsForCapturedText(project, path, disk, text, line)
        } else {
            emptyList()
        }
    data.put(ContextKeys.REVIEW_FILE, file)
    data.put(dev.insight.context.REVIEW_CONTEXT_FILES, allFiles ?: listOf(file))
    return ContextPick(origin, diffScopes(file, line, side, symbols, allFiles, selection), data)
}

/**
 * [data] as actions on [context] see it: when the pick lists several review files (a move's two sides, the files of a word), the
 * [ContextKeys.REVIEW_FILE] of the context's own file instead of the pick's lead file. [data] itself when they already agree.
 */
internal fun reviewDataFor(
    context: CodeContext,
    data: ContextData,
): ContextData {
    val lead = data[ContextKeys.REVIEW_FILE] ?: return data
    val path = context.path ?: return data
    if (lead.path == path || lead.previousPath == path) return data
    val files = data[dev.insight.context.REVIEW_CONTEXT_FILES].orEmpty()
    val own = files.firstOrNull { it.path == path } ?: files.firstOrNull { it.previousPath == path } ?: return data
    return data.copy().put(ContextKeys.REVIEW_FILE, own)
}

/**
 * The picker's scopes for captured [text] at 1-based [line] (null for the whole file only), with optional 1-based [selection] lines.
 */
internal fun capturedSourcePick(
    project: Project,
    origin: ContextOrigin,
    path: String,
    absolutePath: String?,
    text: String,
    line: Int?,
    data: ContextData = ContextData(),
    selection: IntRange? = null,
): ContextPick {
    data.put(SUMMARY_SOURCE_TEXT, text)
    val scopes =
        if (line == null) {
            listOf(sourceFileScope(path, absolutePath, text))
        } else {
            sourceScopes(path, absolutePath, text, line, selection, symbolsForCapturedText(project, path, absolutePath, text, line), null)
        }
    findSourceFile(project, path, absolutePath)?.let { data.put(ContextKeys.VIRTUAL_FILE, it) }
    return ContextPick(origin, scopes, data)
}

/**
 * Captures the caret, selection, VCS hunk and document text on the EDT. The returned builder resolves PSI and assembles
 * scopes under a background read action. Symbol offsets refer to the captured text, including uncommitted edits.
 */
internal fun captureEditorPick(
    project: Project,
    origin: ContextOrigin,
    editor: Editor,
    file: VirtualFile,
): () -> ContextPick {
    val document = editor.document
    val caret = editor.caretModel.currentCaret
    val offset = caret.offset
    val line = document.getLineNumber(offset) + 1
    val selection =
        caret.takeIf { it.hasSelection() }?.let {
            val first = document.getLineNumber(it.selectionStart) + 1
            // A selection ending at the start of a line does not cover that line.
            val endLine = document.getLineNumber(it.selectionEnd)
            val last =
                if (it.selectionEnd > it.selectionStart &&
                    document.getLineStartOffset(endLine) == it.selectionEnd
                ) {
                    endLine
                } else {
                    endLine + 1
                }
            first..maxOf(first, last)
        }
    val text = document.immutableCharSequence
    val hunk = vcsHunk(project, editor, line)
    val absolutePath = file.path
    val path = ProjectPaths.relative(project, absolutePath)
    return {
        val snapshot = text.toString()
        val psi =
            if (DumbService.isDumb(project)) {
                null
            } else {
                PsiDocumentManager
                    .getInstance(project)
                    .getPsiFile(document)
                    ?.takeIf { it.isValid && it.virtualFile == file }
            }
        val matchingPsi = psi?.takeIf { it.text == snapshot }
        val symbols =
            when {
                matchingPsi != null -> enclosingSymbols(matchingPsi, offset)
                psi != null -> symbolsAtOffsetInText(project, path, snapshot, offset, psi.fileType)
                else -> emptyList()
            }
        val scopes = sourceScopes(path, absolutePath, snapshot, line, selection, symbols, hunk)
        val data =
            ContextData()
                .put(ContextKeys.VIRTUAL_FILE, file)
                .put(ContextKeys.EDITOR, editor)
                .put(ContextKeys.OFFSET, offset)
                .put(SUMMARY_SOURCE_TEXT, snapshot)
        matchingPsi?.let { data.put(ContextKeys.PSI_FILE, it) }
        ContextPick(origin, scopes, data)
    }
}

/** The 1-based lines of the VCS change around 1-based [line], when the editor's file is tracked and changed there. */
private fun vcsHunk(
    project: Project,
    editor: Editor,
    line: Int,
): IntRange? = vcsHunkLines(project, editor.document, line)
