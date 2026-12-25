package dev.insight.codereview

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import dev.insight.agent.findSourceFile
import dev.insight.context.ContextData
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.capturedSourcePick
import dev.insight.model.SkipReason
import dev.insight.model.SkippedFile

/**
 * The skipped file shown in row [index] of the Skipped list, whose [rows] are the listing of [skipped] files (up to its
 * limit) and a last "N more" row; null for that row and for files whose text cannot be shown (binary or unreadable).
 */
internal fun skippedFileAtRow(
    skipped: List<SkippedFile>,
    rows: List<String>,
    index: Int,
): SkippedFile? {
    val row = rows.getOrNull(index) ?: return null
    if (row.startsWith("… ") && row.endsWith(" more")) return null
    return skipped.getOrNull(index)?.takeIf { it.reason != SkipReason.BINARY && it.reason != SkipReason.UNREADABLE }
}

/**
 * The picker's scopes for a skipped [file]: its current text, as the reader would see it in the editor. Null when the project
 * file is not found. Takes a read action.
 */
internal fun skippedFilePick(
    project: Project,
    file: SkippedFile,
    data: ContextData = ContextData(),
): ContextPick? {
    val virtual = findSourceFile(project, file.path, null) ?: return null
    val text = FileDocumentManager.getInstance().getDocument(virtual)?.text ?: return null
    return capturedSourcePick(project, ContextOrigin.OTHER, file.path, virtual.path, text, null, data)
}
