package dev.insight.context

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.ui.awt.RelativePoint
import dev.insight.agent.ProjectSandbox
import dev.insight.core.ProjectPaths
import javax.swing.JComponent

/** Opens a picker at a source element, using the live document when it is available; anchored at [at]. */
internal fun showElementContext(
    project: Project,
    element: PsiElement?,
    owner: JComponent,
    at: RelativePoint = RelativePoint.getCenterOf(owner),
) {
    if (element == null) return
    prepareContextPicker(project, owner, at) {
        if (!element.isValid) return@prepareContextPicker null
        val source = element.navigationElement
        val file = source.containingFile?.virtualFile ?: return@prepareContextPicker null
        // Only local files can hold secrets or escape the project; library and JDK sources in jars stay pickable.
        if (file.isInLocalFileSystem && ProjectSandbox(project).locationDenial(file) != null) return@prepareContextPicker null
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return@prepareContextPicker null
        val offset = source.textRange?.startOffset?.coerceIn(0, document.textLength) ?: return@prepareContextPicker null
        capturedSourcePick(
            project,
            ContextOrigin.OTHER,
            ProjectPaths.relative(project, file.path),
            file.path,
            document.text,
            document.getLineNumber(offset) + 1,
        )
    }
}
