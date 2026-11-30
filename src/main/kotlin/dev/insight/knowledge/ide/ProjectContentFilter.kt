package dev.insight.knowledge.ide

import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.GeneratedSourcesFilter
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.VirtualFile

/**
 * Decides with the project model whether a file or directory is knowledge material. The VFS does not honor excluded or
 * ignored folders, so every walk or listing must filter with this. A file is accepted when it lies inside a project root,
 * belongs to project content, is neither excluded, generated nor ignored (by file type or VCS), and is not the plugin's own
 * data or a tooling directory (see [isExcludedPath]). Names such as `build` are judged by the project model, not by name.
 * Call inside a read action.
 */
internal class ProjectContentFilter(private val project: Project) {
    private val index = ProjectFileIndex.getInstance(project)
    private val changes = ChangeListManager.getInstance(project)
    private val types = FileTypeRegistry.getInstance()

    fun accepts(file: VirtualFile): Boolean {
        if (!file.isValid || !ProjectPaths.contains(project, file)) return false
        if (isExcludedPath(ProjectPaths.relative(project, file), file.isDirectory)) return false
        if (!index.isInContent(file) || index.isExcluded(file)) return false
        if (index.isInGeneratedSources(file) || GeneratedSourcesFilter.isGeneratedSourceByAnyFilter(file, project)) return false
        return !types.isFileIgnored(file) && !changes.isIgnoredFile(file)
    }
}
