package dev.insight.diff.git

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsException
import dev.insight.diff.ReviewChanges
import dev.insight.diff.ReviewComparison
import dev.insight.diff.ReviewDiffMode
import dev.insight.diff.ReviewDiffProvider
import dev.insight.diff.ReviewDiffRequest
import dev.insight.diff.ReviewRepository
import git4idea.GitVcs
import git4idea.changes.GitChangeUtils
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun gitRepositories(project: Project): List<GitRepository> {
    // VCS mappings initialize asynchronously; wait for them and ensure each Git root's repository is created.
    val vcsManager = ProjectLevelVcsManager.getInstance(project)
    val initialized = CompletableDeferred<Unit>()
    vcsManager.runAfterInitialization { initialized.complete(Unit) }
    initialized.await()
    return withContext(Dispatchers.IO) {
        val manager = GitRepositoryManager.getInstance(project)
        vcsManager.getRootsUnderVcs(GitVcs.getInstance(project)).forEach { manager.getRepositoryForRoot(it) }
        manager.repositories
    }
}

class GitReviewDiffProvider : ReviewDiffProvider {
    override suspend fun repositories(project: Project): List<ReviewRepository> =
        gitRepositories(project).sortedBy { it.root.path }.map { repository ->
            ReviewRepository(
                repository.root.path,
                (
                    listOf("HEAD", "HEAD^") +
                        repository.branches.localBranches.map { it.name } +
                        repository.branches.remoteBranches.map { it.name }
                ).distinct(),
            )
        }

    override fun changes(
        project: Project,
        request: ReviewDiffRequest,
    ): ReviewChanges? {
        val root =
            GitRepositoryManager
                .getInstance(project)
                .repositories
                .firstOrNull { it.root.path == request.repository }
                ?.root ?: return null

        fun handler(
            command: GitCommand,
            vararg args: String,
        ): GitLineHandler {
            val handler = GitLineHandler(project, root, command)
            handler.setSilent(true)
            handler.addParameters(*args)
            return handler
        }

        fun command(
            command: GitCommand,
            vararg args: String,
        ): String =
            Git
                .getInstance()
                .runCommand(handler(command, *args))
                .getOutputOrThrow()
                .trim()

        fun resolve(ref: String): String =
            command(GitCommand.REV_PARSE, "--verify", "--end-of-options", "$ref^{commit}")
                .also { if (!it.matches(Regex("[0-9a-fA-F]{40,64}"))) throw VcsException("Cannot resolve commit: $ref") }
        val base = resolve(request.base)
        val target = if (request.mode.usesWorkingTree) null else resolve(request.target)
        val before =
            if (request.mode == ReviewDiffMode.MERGE_BASE) {
                val result = Git.getInstance().runCommand(handler(GitCommand.MERGE_BASE, base, target!!))
                if (result.exitCode == 1) throw VcsException("No common ancestor between ${request.base} and ${request.target}")
                result.getOutputOrThrow().trim()
            } else {
                base
            }
        val comparison = ReviewComparison(request, before, target)
        val changes =
            (
                if (request.mode.usesWorkingTree) {
                    GitChangeUtils.getDiffWithWorkingDir(project, root, before, null, false, true)
                } else {
                    GitChangeUtils.getDiff(project, root, before, target, null)
                }
            ).toMutableList()
        if (request.mode.usesWorkingTree) {
            // Git sees disk content. A tracked file changed only in an unsaved editor must also be reviewed.
            val listed = changes.mapNotNullTo(hashSetOf()) { (it.afterRevision ?: it.beforeRevision)?.file?.path }
            changes += unsavedTrackedChanges(project, root, before, listed)
        }
        // The changelist cache can lag behind the selected repository's working tree.
        val untrackedPaths = if (request.mode.usesWorkingTree) Git.getInstance().untrackedFilePaths(project, root, null) else emptySet()
        return ReviewChanges(changes, comparison, untrackedPaths)
    }
}
