package dev.insight.diff.git

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsException
import dev.insight.diff.CommitRangeHistory
import dev.insight.diff.ReviewChanges
import dev.insight.diff.ReviewComparison
import dev.insight.diff.ReviewDiffMode
import dev.insight.diff.ReviewDiffProvider
import dev.insight.diff.ReviewDiffRequest
import dev.insight.diff.ReviewRepository
import dev.insight.diff.SemanticMetrics
import dev.insight.diff.parseCommitLogOutput
import dev.insight.diff.validateCommitRange
import git4idea.GitVcs
import git4idea.changes.GitChangeUtils
import git4idea.commands.Git
import git4idea.commands.GitBinaryHandler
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

    override fun commitRangeHistory(
        project: Project,
        repository: String,
        range: String,
        maxCommits: Int,
        pathSpecs: List<String>,
    ): CommitRangeHistory? {
        val root =
            GitRepositoryManager
                .getInstance(project)
                .repositories
                .firstOrNull { it.root.path == repository }
                ?.root ?: return null
        val validated = validateCommitRange(range)
        val logHandler =
            GitLineHandler(project, root, GitCommand.LOG).apply {
                setSilent(true)
                addParameters(
                    "--first-parent",
                    "-m",
                    "--root",
                    "--max-count=${maxCommits + 1}",
                    "--name-status",
                    "-M",
                    "--format=%x1e%H%x1f%h%x1f%at%x1f%an%x1f%s",
                    "--end-of-options",
                    validated,
                )
                if (pathSpecs.isNotEmpty()) {
                    addParameters("--")
                    addParameters(pathSpecs)
                }
            }
        val output = Git.getInstance().runCommand(logHandler).getOutputOrThrow()
        val parsed = parseCommitLogOutput(output)
        val truncated = parsed.size > maxCommits
        val commits = (if (truncated) parsed.take(maxCommits) else parsed).reversed()
        var baselineHash: String? = null
        var baselineShortHash: String? = null
        var baselineSubject: String? = null
        var baselineTimestampSeconds: Long? = null
        if (commits.isNotEmpty()) {
            val parentHandler =
                GitLineHandler(project, root, GitCommand.LOG).apply {
                    setSilent(true)
                    addParameters("-n", "1", "--format=%H%x1f%h%x1f%at%x1f%s", "${commits.first().hash}^")
                }
            val parentLine =
                try {
                    Git
                        .getInstance()
                        .runCommand(parentHandler)
                        .getOutputOrThrow()
                        .trim()
                } catch (_: VcsException) {
                    ""
                }
            val parts = parentLine.split('\u001f', limit = 4)
            if (parts.size == 4 && parts[0].isNotBlank()) {
                baselineHash = parts[0].trim()
                baselineShortHash = parts[1].trim()
                baselineTimestampSeconds = parts[2].trim().toLongOrNull()
                baselineSubject = parts[3]
            }
        }
        return CommitRangeHistory(
            range = validated,
            repository = repository,
            baselineHash = baselineHash,
            baselineShortHash = baselineShortHash,
            baselineSubject = baselineSubject,
            baselineTimestampSeconds = baselineTimestampSeconds,
            commits = commits,
            truncated = truncated,
        )
    }

    override fun readFileAtRevision(
        project: Project,
        repository: String,
        revision: String,
        path: String,
    ): String? {
        val root =
            GitRepositoryManager
                .getInstance(project)
                .repositories
                .firstOrNull { it.root.path == repository }
                ?.root ?: return null
        val handler =
            GitBinaryHandler(project, root, GitCommand.SHOW).apply {
                setSilent(true)
                addParameters("$revision:$path")
            }
        val bytes =
            try {
                handler.run()
            } catch (_: VcsException) {
                return null
            }
        if (bytes.size > SemanticMetrics.MAX_TEXT) return null
        val inspectLimit = minOf(bytes.size, BINARY_PROBE_BYTES)
        for (i in 0 until inspectLimit) {
            if (bytes[i] == 0.toByte()) return null
        }
        return String(bytes, Charsets.UTF_8)
    }

    private companion object {
        const val BINARY_PROBE_BYTES = 8192
    }
}
