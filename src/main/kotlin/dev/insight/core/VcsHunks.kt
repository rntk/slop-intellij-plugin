package dev.insight.core

import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ex.LineStatusTrackerI
import com.intellij.openapi.vcs.impl.LineStatusTrackerManager

/**
 * The 1-based lines of the VCS change around 1-based [line] in [document], when its file is tracked and changed there;
 * null for an unchanged line, a pure deletion or an untracked document.
 */
fun vcsHunkLines(
    project: Project,
    document: Document,
    line: Int,
): IntRange? {
    val tracker: LineStatusTrackerI<*>? = LineStatusTrackerManager.getInstance(project).getLineStatusTracker(document)
    return tracker?.getRangeForLine(line - 1)?.takeIf { it.line2 > it.line1 }?.let { (it.line1 + 1)..it.line2 }
}
