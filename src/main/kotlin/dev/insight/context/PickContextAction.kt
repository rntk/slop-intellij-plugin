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
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.awt.RelativePoint
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.SourceSide
import dev.insight.core.ProjectPaths
import dev.insight.core.captureDiffSelection
import dev.insight.diff.REVIEW_CONTEXT_FILES
import dev.insight.diff.REVIEW_CONTEXT_SESSION
import dev.insight.diff.REVIEW_DIFF_SESSION
import dev.insight.diff.ReviewDiffCaret
import dev.insight.diff.reviewDiffCaret
import dev.insight.diff.reviewDiffLocation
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
        val project = e.project
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: if (editor == null) elementFile(e) else null
        e.presentation.isEnabledAndVisible = project != null &&
            when {
                // A review canvas or other plugin page shown in an editor tab has no code of its own.
                file is LightVirtualFile && editor == null -> false
                editor == null && selectedChanges(e).isNotEmpty() -> true
                editor == null && selectedFiles(e).size > 1 -> selectedFiles(e).any { isProjectEntry(project, it) }
                file?.isDirectory == true -> isProjectEntry(project, file)
                editor != null -> file != null || e.getData(DiffDataKeys.DIFF_REQUEST) != null
                else -> file != null && !file.fileType.isBinary
            }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val diffRequest = e.getData(DiffDataKeys.DIFF_REQUEST)
        val diff = reviewDiffCaret(e)
        val editor = diff?.editor ?: e.getData(CommonDataKeys.EDITOR) ?: e.getData(DiffDataKeys.CURRENT_EDITOR)
        val selectedFile = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: if (editor == null) elementFile(e) else null
        if (editor == null) {
            val owner = e.getData(PlatformDataKeys.CONTEXT_COMPONENT) ?: e.inputEvent?.component ?: return
            val at = RelativePoint(owner, Point(owner.width / 2, owner.height / 2))
            val changes = selectedChanges(e)
            if (changes.isNotEmpty()) return showChangesPicker(project, changes, owner, at)
            val files = selectedFiles(e)
            if (files.size > 1) return prepareContextPicker(project, owner, at) { multiFilePick(project, files) }
        }
        if (editor == null || selectedFile?.isDirectory == true && diffRequest == null) {
            val file = selectedFile ?: return
            val owner = e.getData(PlatformDataKeys.CONTEXT_COMPONENT) ?: e.inputEvent?.component ?: return
            val element = if (file.isDirectory || DumbService.isDumb(project)) null else e.getData(CommonDataKeys.PSI_ELEMENT)
            prepareContextPicker(project, owner, RelativePoint(owner, Point(owner.width / 2, owner.height / 2))) {
                if (!file.isValid) return@prepareContextPicker null
                // Content is read from disk below: never a file outside the project directory, behind a leaving symlink, or credentials.
                if (ProjectSandbox(project).locationDenial(file) != null) return@prepareContextPicker null
                val path = ProjectPaths.relative(project, file.path)
                if (file.isDirectory) {
                    val data = ContextData().put(ContextKeys.VIRTUAL_FILE, file)
                    ContextPick(ContextOrigin.OTHER, listOf(projectDirectoryScope(project, file)), data)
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
        // The editor text goes to the picker and its exports: a local file outside the project directory or with credentials stays out.
        val editorFile = FileDocumentManager.getInstance().getFile(editor.document)
        val openFile = selectedFile ?: editorFile
        val localFiles =
            if (diff != null || diffRequest !is ContentDiffRequest) {
                listOfNotNull(selectedFile, editorFile).distinct().filter { it.fileSystem.protocol == LocalFileSystem.PROTOCOL }
            } else {
                emptyList()
            }
        val origin = if (diffRequest != null) ContextOrigin.IDE_DIFF else ContextOrigin.EDITOR
        val prepare: () -> ContextPick? =
            when {
                diff != null && diffRequest is ContentDiffRequest ->
                    captureReviewDiffPick(project, diff, diffRequest, e.getData(DiffDataKeys.DIFF_VIEWER))
                diffRequest is ContentDiffRequest ->
                    captureStandaloneDiffPick(
                        project,
                        e,
                        editor,
                        diffRequest,
                        selectedFile = selectedFile,
                    ) { file -> captureEditorPick(project, origin, editor, file) }
                else -> openFile?.let { captureEditorPick(project, origin, editor, it) }
            } ?: return
        val guarded: () -> ContextPick? =
            if (localFiles.isEmpty()) {
                prepare
            } else {
                {
                    val withheld = ProjectSandbox(project).locationDenials(fresh = true)
                    if (localFiles.any { withheld(it) != null }) null else prepare()
                }
            }
        prepareContextPicker(project, editor.contentComponent, JBPopupFactory.getInstance().guessBestPopupLocation(editor), guarded)
    }
}

/** The file of the symbol a view without a file selection points at, such as a call or type hierarchy, or Find Usages. */
private fun elementFile(e: AnActionEvent): VirtualFile? {
    val element = e.getData(CommonDataKeys.PSI_ELEMENT) ?: return null
    return if (element.isValid) element.navigationElement?.containingFile?.virtualFile else null
}

/** The VCS changes selected in a changes browser, such as the Commit tool window or a commit's files in the Git log. */
private fun selectedChanges(e: AnActionEvent): List<Change> =
    (e.getData(VcsDataKeys.SELECTED_CHANGES) ?: e.getData(VcsDataKeys.CHANGES))?.toList().orEmpty()

/** The files and folders selected together, such as in the Project view; a single entry for an ordinary selection. */
private fun selectedFiles(e: AnActionEvent): List<VirtualFile> =
    e
        .getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
        ?.filter { it.isValid && it !is LightVirtualFile }
        ?.distinct()
        .orEmpty()

/** Whether [file] is project content, or a folder holding a content root. */
private fun isProjectEntry(
    project: Project,
    file: VirtualFile,
): Boolean =
    ProjectFileIndex.getInstance(project).isInContent(file) ||
        file.isDirectory &&
        ProjectRootManager.getInstance(project).contentRoots.any { VfsUtilCore.isAncestor(file, it, false) }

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
    val selection = caret.side?.let { captureDiffSelection(viewer, request, editor, it) }
    return { reviewDiffPick(project, ContextOrigin.IDE_DIFF, file, line, side, files, data, selection) }
}
