package dev.insight.diff

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.insight.context.ContextData
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.capturedSourcePick
import dev.insight.context.multiFilePick

/**
 * The picker's scopes for untracked [files] of the Diff start page: one file as its current text (so unsaved edits count), several
 * as one multi-file scope. Files that are gone, binary or have no document are skipped; null when none is left. Hosts add their
 * extras through [enrich], which receives the pick's data. Takes a read action.
 */
internal fun untrackedFilesPick(
    project: Project,
    files: List<UntrackedFile>,
    enrich: (ContextData) -> Unit = {},
): ContextPick? {
    val resolved =
        files
            .distinctBy { it.absolutePath }
            .mapNotNull { file ->
                LocalFileSystem.getInstance().findFileByPath(file.absolutePath)?.takeIf { it.isValid && !it.isDirectory }?.let {
                    file to
                        it
                }
            }.filter { (_, virtual) -> !virtual.fileType.isBinary }
    if (resolved.isEmpty()) return null
    val data = ContextData().also(enrich)
    if (resolved.size > 1) {
        val pick = multiFilePick(project, resolved.map { it.second }) ?: return null
        enrich(pick.data)
        return pick
    }
    val (file, virtual) = resolved.single()
    val text = FileDocumentManager.getInstance().getDocument(virtual)?.text ?: return null
    return capturedSourcePick(project, ContextOrigin.OTHER, file.path, file.absolutePath, text, null, data)
}
