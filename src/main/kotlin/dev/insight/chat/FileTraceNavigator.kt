package dev.insight.chat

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
import dev.insight.ui.runOnEdtWithWriteIntent
import java.lang.ref.WeakReference

/**
 * Open live source only when it still matches; historical reads always keep their original coordinates.
 * Snapshot files are reused only while an editor still shows them, so the open editors own them and closing one releases it.
 */
internal class FileTraceNavigator(
    private val project: Project,
) {
    private fun openSnapshot(document: TraceDocument): VirtualFile? =
        FileEditorManager.getInstance(project).openFiles.firstOrNull { it.getUserData(SNAPSHOT_OF)?.refersTo(document) == true }

    fun open(
        document: TraceDocument,
        lines: IntRange,
    ) {
        if (project.isDisposed || lines.isEmpty() || lines.first < 1 || lines.last > document.starts.size) return
        // Swing link callbacks can run on the EDT without implicit read access.
        runOnEdtWithWriteIntent {
            val text = StringUtil.convertLineSeparators(document.text)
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
