package dev.insight.context

import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.PlatformDataKeys
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.psi.PsiFile
import com.intellij.ui.awt.RelativePoint
import dev.insight.agent.SourceSide
import dev.insight.core.resolveDiffCaret
import dev.insight.diff.REVIEW_CONTEXT_FILES
import dev.insight.diff.REVIEW_CONTEXT_SESSION
import dev.insight.diff.REVIEW_DIFF_SESSION
import dev.insight.diff.ReviewDiffCaret
import dev.insight.diff.reviewDiffCaret
import dev.insight.diff.reviewDiffLocation
import dev.insight.knowledge.ide.ProjectPaths
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import java.awt.Point

/**
 * Opens the context picker at the caret, offering the selection, line, enclosing symbols, changed lines and file.
 * Diff summaries use the comparison's captured contents, including when the file on disk has changed.
 */
internal class PickContextAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: e.getData(DiffDataKeys.CURRENT_EDITOR)
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null &&
            when {
                file?.isDirectory == true ->
                    ProjectFileIndex.getInstance(project).isInContent(file) ||
                        ProjectRootManager.getInstance(project).contentRoots.any { VfsUtilCore.isAncestor(file, it, false) }
                editor != null -> file != null || e.getData(DiffDataKeys.DIFF_REQUEST) != null
                else -> file != null && !file.fileType.isBinary
            }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val diffRequest = e.getData(DiffDataKeys.DIFF_REQUEST)
        val diff = reviewDiffCaret(e)
        val editor = diff?.editor ?: e.getData(CommonDataKeys.EDITOR) ?: e.getData(DiffDataKeys.CURRENT_EDITOR)
        val selectedFile = e.getData(CommonDataKeys.VIRTUAL_FILE)
        if (editor == null || selectedFile?.isDirectory == true && diffRequest == null) {
            val file = selectedFile ?: return
            val owner = e.getData(PlatformDataKeys.CONTEXT_COMPONENT) ?: e.inputEvent?.component ?: return
            val element = if (file.isDirectory || DumbService.isDumb(project)) null else e.getData(CommonDataKeys.PSI_ELEMENT)
            prepareContextPicker(project, owner, RelativePoint(owner, Point(owner.width / 2, owner.height / 2))) {
                if (!file.isValid) return@prepareContextPicker null
                val path = ProjectPaths.relative(project, file.path)
                if (file.isDirectory) {
                    val data = ContextData().put(ContextKeys.VIRTUAL_FILE, file)
                    val preview = file.children.joinToString("\n", limit = 250) { it.name + if (it.isDirectory) "/" else "" }
                    val scope =
                        CodeContext(
                            ContextScopeKind.DIRECTORY,
                            "Directory ${path.ifEmpty { "." }}",
                            path,
                            file.path,
                            null,
                            SourceSide.CURRENT,
                            capContext(preview),
                            files = emptyList(),
                        )
                    ContextPick(ContextOrigin.OTHER, listOf(scope), data)
                } else {
                    val document = FileDocumentManager.getInstance().getDocument(file) ?: return@prepareContextPicker null
                    val line =
                        element
                            ?.takeIf { it.isValid && it !is PsiFile && it.containingFile?.virtualFile == file }
                            ?.textRange
                            ?.startOffset
                            ?.coerceIn(0, document.textLength)
                            ?.let { document.getLineNumber(it) + 1 }
                    capturedSourcePick(project, ContextOrigin.OTHER, path, file.path, document.text, line)
                }
            }
            return
        }
        val prepare =
            if (diff != null && diffRequest is ContentDiffRequest) {
                captureReviewDiffPick(project, diff, diffRequest, e.getData(DiffDataKeys.DIFF_VIEWER))
            } else {
                val standaloneDiff =
                    (diffRequest as? ContentDiffRequest)?.let { request ->
                        captureStandaloneDiffPick(project, e, editor, request) { file ->
                            captureEditorPick(project, ContextOrigin.IDE_DIFF, editor, file)
                        }
                    }
                val origin = if (diffRequest != null) ContextOrigin.IDE_DIFF else ContextOrigin.EDITOR
                standaloneDiff ?: (selectedFile ?: FileDocumentManager.getInstance().getFile(editor.document))
                    ?.let { captureEditorPick(project, origin, editor, it) } ?: return
            }
        prepareContextPicker(project, editor.contentComponent, JBPopupFactory.getInstance().guessBestPopupLocation(editor), prepare)
    }
}

/** Captures the selection in source coordinates before building the picker off the EDT. */
internal fun captureReviewDiffPick(
    project: Project,
    caret: ReviewDiffCaret,
    request: ContentDiffRequest,
    viewer: Any?,
): () -> ContextPick {
    val file = caret.file
    val side =
        when (caret.side) {
            0 -> SourceSide.BEFORE
            1 -> SourceSide.AFTER
            else -> if (file.status == "deleted") SourceSide.BEFORE else SourceSide.AFTER
        }
    val location =
        reviewDiffLocation(caret) ?: ReviewCodeLocation(
            file.path,
            file.fullFileText.orEmpty(),
            1,
            0,
            file.absolutePath,
            side,
            reviewFile = file,
        )
    val editor = caret.editor
    val sessionProvider = request.getUserData(REVIEW_DIFF_SESSION)
    val requestSession = sessionProvider?.invoke()?.takeIf { it.contains(file) }
    val data = if (requestSession == null) ReviewCodeNavigation.reviewContext(editor.contentComponent, location) else ContextData()
    data.put(ContextKeys.EDITOR, editor).put(ContextKeys.OFFSET, editor.caretModel.offset)
    val line = caret.line?.plus(1)
    if (requestSession != null) {
        sessionProvider?.let { data.put(REVIEW_CONTEXT_SESSION, it) }
        requestSession.addPickerActions(data, file, line)
    }
    val files = requestSession?.files ?: data[REVIEW_CONTEXT_FILES]
    val selected = editor.caretModel.currentCaret
    val selection =
        if (caret.side != null && selected.hasSelection()) {
            val document = editor.document
            val start = document.getLineNumber(selected.selectionStart)
            val end = document.getLineNumber(selected.selectionEnd - 1)
            val first = resolveDiffCaret(viewer, request, editor, start)
            val last = resolveDiffCaret(viewer, request, editor, end)
            if (first.side == caret.side && last.side == caret.side && first.line >= 0 && last.line - first.line == end - start) {
                (first.line + 1)..(last.line + 1)
            } else {
                null
            }
        } else {
            null
        }
    return { reviewDiffPick(project, ContextOrigin.IDE_DIFF, file, line, side, files, data, selection) }
}
