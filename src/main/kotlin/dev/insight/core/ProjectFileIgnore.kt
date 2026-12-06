package dev.insight.core

import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.VirtualFile

/**
 * Shared platform ignore check (ignored file types and VCS-ignored files) for project file walks.
 * Callers layer their own scope rules (generated sources, user exclusion globs, private Insight data) on top.
 */
class ProjectFileIgnore(
    project: Project,
) {
    private val changes = ChangeListManager.getInstance(project)
    private val types = FileTypeRegistry.getInstance()

    fun isIgnored(file: VirtualFile): Boolean = types.isFileIgnored(file) || changes.isIgnoredFile(file)
}
