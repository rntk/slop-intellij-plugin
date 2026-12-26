package dev.insight.review.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.ReadonlyStatusHandler
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.InsightBundle
import dev.insight.ui.runOnEdtWithWriteIntent

/** What came of deleting text from a report's file. */
internal sealed interface ReportDeletionResult {
    /** The text is gone from the saved file, whose document now holds [document]'s text. */
    class Deleted(
        val document: Document,
    ) : ReportDeletionResult

    /** The file is gone or no longer holds the text the report was rendered from; nothing was deleted. */
    data object SourceChanged : ReportDeletionResult

    /** The file stayed read-only, or another report was shown meanwhile; nothing was deleted. */
    data object Abandoned : ReportDeletionResult
}

/**
 * Deletes [ranges], in ascending order, from the report [file] as one undoable command and saves it, provided the file still
 * starts with [shownText], the text the ranges refer to. Making the file writable may ask the user, so [stillShown] is checked
 * after it. Runs on the EDT.
 */
internal fun deleteFromReportFile(
    project: Project,
    file: VirtualFile?,
    shownText: String?,
    ranges: List<IntRange>,
    stillShown: () -> Boolean,
): ReportDeletionResult {
    // shownText may be only the start of a long report; every deleted range lies within it.
    fun showsSourceOf(document: Document) = shownText != null && document.immutableCharSequence.startsWith(shownText)
    var result: ReportDeletionResult = ReportDeletionResult.Abandoned
    runOnEdtWithWriteIntent delete@{
        val manager = FileDocumentManager.getInstance()
        val target = file?.takeIf { it.isValid }
        val document = target?.let(manager::getDocument)
        if (target == null || document == null || !showsSourceOf(document)) {
            result = ReportDeletionResult.SourceChanged
            return@delete
        }
        if (ReadonlyStatusHandler.getInstance(project).ensureFilesWritable(listOf(target)).hasReadonlyFiles()) return@delete
        if (!stillShown()) return@delete
        var edited = false
        WriteCommandAction.runWriteCommandAction(
            project,
            InsightBundle.message("context.action.report.delete"),
            null,
            Runnable {
                if (target.isValid && document.isWritable && showsSourceOf(document)) {
                    for (range in ranges.asReversed()) document.deleteString(range.first, range.last + 1)
                    edited = true
                }
            },
        )
        if (!edited) {
            result = ReportDeletionResult.SourceChanged
            return@delete
        }
        manager.saveDocument(document)
        result = ReportDeletionResult.Deleted(document)
    }
    return result
}
