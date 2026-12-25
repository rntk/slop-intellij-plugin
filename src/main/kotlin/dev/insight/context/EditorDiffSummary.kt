package dev.insight.context

import com.intellij.diff.contents.DiffContent
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.contents.EmptyContent
import com.intellij.diff.contents.FileContent
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.SourceSide
import dev.insight.callgraph.DiffService
import dev.insight.core.ProjectPaths
import dev.insight.core.captureDiffSelection
import dev.insight.core.resolveDiffCaret
import dev.insight.diff.reviewPatch
import dev.insight.model.ReviewFile
import dev.insight.model.reviewFingerprint

internal val EDITOR_DIFF_SUMMARY = ContextKey<EditorDiffSummary>("editorDiffSummary")

/** The text in a standalone IDE comparison when the picker opened. */
internal class EditorDiffSummary(
    private val path: String,
    private val absolutePath: String?,
    private val before: String,
    private val after: String,
    private val status: String,
    private val beforeLabel: String,
    private val afterLabel: String,
) {
    fun reviewFile(): ReviewFile =
        ReviewFile(
            path,
            absolutePath ?: path,
            null,
            status,
            reviewPatch(before, after, DiffService.lineChanges(before, after)),
            reviewFingerprint(path, "", status, before, after, ""),
            before,
            after,
            beforeLabel,
            afterLabel,
        )

    internal fun matches(file: ReviewFile): Boolean {
        val matchesPath = if (absolutePath != null) file.absolutePath == absolutePath else file.path == path
        if (!matchesPath || file.status != status) return false
        val fileBefore = file.before ?: return false
        val fileAfter = file.after ?: return false
        return StringUtil.convertLineSeparators(fileBefore) == StringUtil.convertLineSeparators(before) &&
            StringUtil.convertLineSeparators(fileAfter) == StringUtil.convertLineSeparators(after)
    }
}

/**
 * Captures text and coordinates directly from the two contents of an IDE diff request.
 * [captureEditor] captures the richer PSI-backed pick for the right side of a side-by-side viewer and
 * handles unsupported diff formats after all local source files pass the sandbox check.
 * The unified viewer and the left side map lines from the captured text.
 */
internal fun captureStandaloneDiffPick(
    project: Project,
    event: AnActionEvent,
    editor: Editor,
    request: ContentDiffRequest,
    sandbox: ProjectSandbox = ProjectSandbox(project),
    selectedFile: VirtualFile? = null,
    captureEditor: (VirtualFile) -> (() -> ContextPick)?,
): (() -> ContextPick?)? {
    val contents = request.contents
    val sourceFiles = contents.map { it.sourceFiles() }
    val editorFile = FileDocumentManager.getInstance().getFile(editor.document)
    val localFiles =
        (sourceFiles.flatten() + listOfNotNull(selectedFile, editorFile))
            .filter { it.isInLocalFileSystem }
            .distinct()

    fun guard(build: () -> ContextPick): () -> ContextPick? =
        {
            if (localFiles.isNotEmpty()) {
                val withheld = sandbox.locationDenials(fresh = true)
                if (localFiles.any { withheld(it) != null }) null else build()
            } else {
                build()
            }
        }

    fun fallback() = (selectedFile ?: editorFile)?.let(captureEditor)?.let(::guard)

    if (contents.size != 2) return fallback()
    val (left, right) = contents
    val before = left.capturedText() ?: return fallback()
    val after = right.capturedText() ?: return fallback()
    val file = sourceFiles[1].firstOrNull() ?: sourceFiles[0].firstOrNull()
    val name = request.getUserData(DiffUserDataKeysEx.FILE_NAME) ?: request.title?.substringAfterLast('/') ?: "Diff"
    val path = file?.path?.let { ProjectPaths.relative(project, it) } ?: name
    val status =
        when {
            left is EmptyContent -> "added"
            right is EmptyContent -> "deleted"
            else -> "modified"
        }
    val absolutePath = file?.path
    val beforeLabel = request.contentTitles.getOrNull(0) ?: "Before"
    val afterLabel = request.contentTitles.getOrNull(1) ?: "After"
    val editorLine = editor.caretModel.logicalPosition.line
    val viewer = event.getData(DiffDataKeys.DIFF_VIEWER)
    val coords = resolveDiffCaret(viewer, request, editor, editorLine)
    val index = coords.side
    val line = coords.line
    val buildEditorPick =
        if (!coords.isUnified && index == 1) {
            editorFile?.takeIf { it.isLocalSource() }?.let(captureEditor)
        } else {
            null
        }
    val side = if (index == 0 || index < 0 && right is EmptyContent) SourceSide.BEFORE else SourceSide.AFTER
    val selection = if (buildEditorPick == null) captureDiffSelection(viewer, request, editor, index) else null
    val offset = editor.caretModel.offset
    return guard {
        val beforeText = before.toString()
        val afterText = after.toString()
        val evidence = EditorDiffSummary(path, absolutePath, beforeText, afterText, status, beforeLabel, afterLabel)
        val existing = buildEditorPick?.invoke()
        if (existing != null) {
            existing.data.put(EDITOR_DIFF_SUMMARY, evidence)
            existing
        } else {
            val text = if (side == SourceSide.BEFORE) beforeText else afterText
            val data =
                ContextData()
                    .put(EDITOR_DIFF_SUMMARY, evidence)
                    .put(ContextKeys.EDITOR, editor)
                    .put(ContextKeys.OFFSET, offset)
            val pick =
                capturedSourcePick(
                    project,
                    ContextOrigin.IDE_DIFF,
                    path,
                    absolutePath,
                    text,
                    line.takeIf { it >= 0 }?.plus(1),
                    data,
                    selection,
                )
            ContextPick(pick.origin, pick.candidates.map { it.copy(side = side) }, pick.data)
        }
    }
}

private fun DiffContent.capturedText(): CharSequence? =
    when (this) {
        is DocumentContent -> document.immutableCharSequence
        is EmptyContent -> ""
        else -> null
    }

private fun DiffContent.sourceFiles(): List<VirtualFile> {
    val documentContent = this as? DocumentContent
    return listOfNotNull(
        (this as? FileContent)?.file,
        documentContent?.let { FileDocumentManager.getInstance().getFile(it.document) },
        documentContent?.highlightFile,
    ).filter { it.isLocalSource() }
}

private fun VirtualFile.isLocalSource() = isInLocalFileSystem && !isDirectory
