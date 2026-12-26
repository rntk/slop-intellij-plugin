package dev.insight.canvas

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.LinkedFile
import dev.insight.context.capturedSourcePick
import dev.insight.context.defaultScopeIndex
import dev.insight.core.ProjectPaths

/** The Context picker's scopes for [file], around 1-based [line] of a source file; null when it has no text. Read action. */
internal fun canvasFilePick(
    project: Project,
    file: VirtualFile,
    line: Int?,
): ContextPick? {
    if (!file.isDirectory) {
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return null
        return capturedSourcePick(
            project,
            ContextOrigin.OTHER,
            ProjectPaths.relative(project, file.path),
            file.path,
            document.text,
            line?.coerceIn(1, document.lineCount),
        )
    }
    val path = ProjectPaths.relative(project, file.path)
    val scope =
        CodeContext(
            ContextScopeKind.DIRECTORY,
            "Directory ${path.ifEmpty { "." }}",
            path,
            file.path,
            null,
            SourceSide.CURRENT,
            "",
            // Unlisted: exports and references walk the directory instead of naming it as a file.
            files = emptyList(),
        )
    return ContextPick(ContextOrigin.OTHER, listOf(scope), ContextData().put(ContextKeys.VIRTUAL_FILE, file))
}

/**
 * Adds to [filePick], the scopes of the file picked on card [cardId], those of the card's walk and the whole canvas.
 * [absolutePath] resolves the files these name. The walk is preselected with [defaultToWalk]. Null when there is nothing to pick.
 */
internal fun canvasContextPick(
    session: CanvasSession,
    cardId: String,
    filePick: ContextPick?,
    defaultToWalk: Boolean,
    absolutePath: (String) -> String?,
): ContextPick? {
    val filePath = filePick?.candidates?.firstOrNull { it.kind == ContextScopeKind.FILE }?.path
    val sessionScopes = canvasSessionScopes(session, cardId, filePath)
    val candidates = filePick?.candidates.orEmpty() + sessionScopes
    if (candidates.isEmpty()) return null
    val data = filePick?.data ?: ContextData()
    val linkedPaths = sessionScopes.flatMap { it.files }.distinct()
    if (linkedPaths.isNotEmpty()) {
        data.put(ContextKeys.LINKED_FILES, linkedPaths.map { path -> LinkedFile(path, absolutePath(path)) })
    }
    val walk = if (defaultToWalk) candidates.indexOfFirst { it.kind == ContextScopeKind.CHANGE } else -1
    return ContextPick(ContextOrigin.OTHER, candidates, data, if (walk >= 0) walk else defaultScopeIndex(candidates))
}
