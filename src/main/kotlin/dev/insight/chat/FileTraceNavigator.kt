package dev.insight.chat

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import dev.insight.agent.TraceDocument
import dev.insight.agent.findSourceFile
import dev.insight.core.openInTextEditor
import dev.insight.ui.ProjectUiCoroutineScope
import dev.insight.ui.notifyWorkbench
import dev.insight.ui.runOnEdtWithWriteIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.lang.ref.WeakReference

/**
 * Open live source only when it still matches; historical reads always keep their original coordinates.
 * Snapshot files are reused only while an editor still shows them, so the open editors own them and closing one releases it.
 */
internal class FileTraceNavigator(
    private val project: Project,
) {
    private var loading: Job? = null

    private fun openSnapshot(document: TraceDocument): VirtualFile? =
        FileEditorManager.getInstance(project).openFiles.firstOrNull { it.getUserData(SNAPSHOT_OF)?.refersTo(document) == true }

    fun open(
        document: TraceDocument,
        lines: IntRange,
    ) {
        if (project.isDisposed || lines.isEmpty() || lines.first < 1 || lines.last > document.starts.size) return
        // The latest click wins over one still loading.
        loading?.cancel()
        loading = null
        if (!document.content.spilled) {
            show(document, StringUtil.convertLineSeparators(document.text), lines)
            return
        }
        loading =
            project.service<ProjectUiCoroutineScope>().scope.launch(Dispatchers.EDT + ModalityState.current().asContextElement()) {
                val text =
                    try {
                        withContext(Dispatchers.IO) { StringUtil.convertLineSeparators(document.text) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        unavailable(document, e)
                        return@launch
                    } catch (e: IllegalStateException) {
                        unavailable(document, e)
                        return@launch
                    }
                if (!project.isDisposed) show(document, text, lines)
            }
    }

    private fun unavailable(
        document: TraceDocument,
        cause: Exception,
    ) {
        // Closing the project closes the store the text was spilled to.
        if (project.isDisposed) return
        logger<FileTraceNavigator>().warn("Could not read the captured source", cause)
        notifyWorkbench(project, "Captured source unavailable", document.key.path, NotificationType.WARNING)
    }

    private fun show(
        document: TraceDocument,
        text: String,
        lines: IntRange,
    ) {
        // Swing link callbacks can run on the EDT without implicit read access.
        runOnEdtWithWriteIntent {
            val live =
                if (document.key.kind in setOf("Source", "After") || document.key.kind.startsWith("Project")) {
                    findSourceFile(project, document.key.path, document.key.path)?.takeIf {
                        FileDocumentManager.getInstance().getDocument(it)?.text == text
                    }
                } else {
                    null
                }
            val file =
                live ?: openSnapshot(document) ?: run {
                    val type =
                        FileTypeManager.getInstance().getFileTypeByFileName(
                            if (document.key.kind == "Diff") "read.diff" else document.key.path,
                        )
                    LightVirtualFile(
                        "${document.key.path.substringAfterLast('/')} (${document.key.kind.lowercase()} read snapshot)",
                        type,
                        text,
                    ).apply {
                        isWritable = false
                        putUserData(FileEditorManagerKeys.FORBID_PREVIEW_TAB, true)
                        // An IDE-owned editor can outlive the plugin that created the trace.
                        putUserData(SNAPSHOT_OF, WeakReference(document))
                    }
                }
            val editor =
                OpenFileDescriptor(project, file, lines.first - 1, 0)
                    .openInTextEditor(focus = true) ?: return@runOnEdtWithWriteIntent
            val start = editor.document.getLineStartOffset(lines.first - 1)
            val end = editor.document.getLineEndOffset(lines.last - 1)
            editor.caretModel.moveToOffset(start)
            editor.selectionModel.setSelection(start, end)
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        }
    }

    private companion object {
        val SNAPSHOT_OF = Key.create<WeakReference<TraceDocument>>("insight.fileTrace.snapshotOf")
    }
}
