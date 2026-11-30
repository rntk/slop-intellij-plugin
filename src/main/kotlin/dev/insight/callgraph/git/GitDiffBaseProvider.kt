package dev.insight.callgraph.git

import com.intellij.dvcs.repo.VcsRepositoryManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.Change
import dev.insight.callgraph.DiffBaseProvider
import dev.insight.diff.git.unsavedTrackedChanges
import git4idea.changes.GitChangeUtils
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager

/** Working tree against a Git revision in every repository of the project. Registered by `META-INF/diff-git.xml` only. */
class GitDiffBaseProvider : DiffBaseProvider {
    /** Call off the EDT: this waits for the VCS mappings and Git runs as a process. */
    override suspend fun changes(project: Project, ref: String): Collection<Change>? {
        val repositories = repositories(project)
        if (repositories.isEmpty()) return null
        // Unlike getDiffWithWorkingTree, this throws VcsException for an unknown revision, so the panel can report it.
        val changes = repositories.flatMap { repository ->
            GitChangeUtils.getDiffWithWorkingDir(project, repository.root, ref, null, false, true)
        }
        return changes + unsavedChanges(project, ref, changes.listedPaths(), repositories)
    }

    override suspend fun unsavedChanges(project: Project, ref: String, listedPaths: Set<String>): Collection<Change> =
        unsavedChanges(project, ref, listedPaths, repositories(project))

    private fun unsavedChanges(project: Project, ref: String, listedPaths: Set<String>, repositories: List<GitRepository>) =
        repositories.flatMap { unsavedTrackedChanges(project, it.root, ref, listedPaths) }

    private suspend fun repositories(project: Project): List<GitRepository> {
        // Repository mappings initialize asynchronously; reading the cache immediately can return no roots.
        VcsRepositoryManager.getInstance(project).ensureUpToDate(true)
        return GitRepositoryManager.getInstance(project).repositories
    }

    private fun List<Change>.listedPaths() = mapNotNullTo(hashSetOf()) { (it.afterRevision ?: it.beforeRevision)?.file?.path }
}
