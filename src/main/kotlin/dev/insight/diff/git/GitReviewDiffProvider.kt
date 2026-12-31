package dev.insight.diff.git

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcsUtil.VcsFileUtil
import dev.insight.core.describeFailure
import dev.insight.diff.CommitLogQueryResult
import dev.insight.diff.CommitRangeHistory
import dev.insight.diff.ComparisonCommits
import dev.insight.diff.ReviewChanges
import dev.insight.diff.ReviewComparison
import dev.insight.diff.ReviewDiffMode
import dev.insight.diff.ReviewDiffProvider
import dev.insight.diff.ReviewDiffRequest
import dev.insight.diff.ReviewRepository
import dev.insight.diff.SemanticMetrics
import dev.insight.diff.combineComparisonCommitLogs
import dev.insight.diff.parseCommitLogOutput
import dev.insight.diff.parseComparisonCommitsOutput
import dev.insight.diff.validateCommitRange
import git4idea.GitContentRevision
import git4idea.GitVcs
import git4idea.changes.GitChangeUtils
import git4idea.commands.Git
import git4idea.commands.GitBinaryHandler
import git4idea.commands.GitCommand
import git4idea.commands.GitHandlerInputProcessorUtil
import git4idea.commands.GitLineHandler
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.IdentityHashMap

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
                    listOf("HEAD", "HEAD^", "HEAD~2", "HEAD~5") +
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

        fun logCommits(
            range: String,
            limit: Int = ComparisonCommits.DEFAULT_LIMIT,
        ): CommitLogQueryResult =
            try {
                val output =
                    Git
                        .getInstance()
                        .runCommand(
                            handler(
                                GitCommand.LOG,
                                "--max-count=${limit + 1}",
                                "--format=%x1e%H%x1f%h%x1f%at%x1f%an%x1f%s%x1f%b",
                                "--end-of-options",
                                range,
                            ),
                        ).getOutputOrThrow()
                val parsed = parseComparisonCommitsOutput(output)
                val truncated = parsed.size > limit
                CommitLogQueryResult(if (truncated) parsed.take(limit) else parsed, truncated)
            } catch (e: VcsException) {
                CommitLogQueryResult(error = "Could not load commit history: ${describeFailure(e)}")
            }

        val commits =
            when (request.mode) {
                ReviewDiffMode.MERGE_BASE -> {
                    val inc = logCommits("$before..${target!!}")
                    val rev = if (inc.error == null && inc.commits.isEmpty()) logCommits("$target..$base") else null
                    combineComparisonCommitLogs(inc, rev)
                }
                ReviewDiffMode.REVISIONS -> {
                    val inc = logCommits("$before..${target!!}")
                    val rev = if (inc.error == null) logCommits("$target..$before") else null
                    combineComparisonCommitLogs(inc, rev)
                }
                ReviewDiffMode.WORKING_TREE -> {
                    val headResult =
                        try {
                            resolve("HEAD") to null
                        } catch (e: VcsException) {
                            null to "Could not load commit history: ${describeFailure(e)}"
                        }
                    val head = headResult.first
                    if (head != null) {
                        val inc = logCommits("$before..$head")
                        val rev = if (inc.error == null) logCommits("$head..$before") else null
                        combineComparisonCommitLogs(inc, rev)
                    } else {
                        ComparisonCommits.unavailable(headResult.second!!)
                    }
                }
                ReviewDiffMode.LOCAL -> ComparisonCommits.EMPTY
            }
        // The changelist cache can lag behind the selected repository's working tree.
        val untrackedPaths = if (request.mode.usesWorkingTree) Git.getInstance().untrackedFilePaths(project, root, null) else emptySet()
        return ReviewChanges(changes, comparison, untrackedPaths, commits)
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
        // Skip huge blobs (lockfiles, generated files) before `git show` loads them whole.
        val size = blobSize(project, root, "$revision:$path") ?: return null
        if (size > SemanticMetrics.MAX_TEXT) return null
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

    override fun revisionSize(
        project: Project,
        revision: ContentRevision,
    ): Long? {
        if (revision !is GitContentRevision) return null
        val repository = GitRepositoryManager.getInstance(project).getRepositoryForFileQuick(revision.file) ?: return null
        val relative = VcsFileUtil.relativePath(repository.root, revision.file)
        return blobSize(project, repository.root, "${revision.revisionNumber.asString()}:$relative")
    }

    override fun revisionSizes(
        project: Project,
        revisions: Collection<ContentRevision>,
    ): Map<ContentRevision, Long> {
        val manager = GitRepositoryManager.getInstance(project)
        val byRoot = LinkedHashMap<VirtualFile, MutableList<Pair<ContentRevision, String>>>()
        for (revision in revisions) {
            if (revision !is GitContentRevision) continue
            val repository = manager.getRepositoryForFileQuick(revision.file) ?: continue
            val relative = VcsFileUtil.relativePath(repository.root, revision.file)
            val spec = "${revision.revisionNumber.asString()}:$relative"
            byRoot.getOrPut(repository.root) { mutableListOf() } += revision to spec
        }
        if (byRoot.isEmpty()) return emptyMap()
        val result = IdentityHashMap<ContentRevision, Long>()
        for ((root, entries) in byRoot) {
            val (multiline, batchable) = entries.partition { '\n' in it.second || '\r' in it.second }
            for ((revision, spec) in multiline) {
                blobSize(project, root, spec)?.let { result[revision] = it }
            }
            if (batchable.isNotEmpty()) {
                val sizes = blobSizes(project, root, batchable.map { it.second }.distinct())
                for ((revision, spec) in batchable) {
                    sizes[spec]?.let { result[revision] = it }
                }
            }
        }
        return result
    }

    /** Sizes in bytes of the blobs [specs] (`<revision>:<path>`), read in one `cat-file --batch-check` call. */
    private fun blobSizes(
        project: Project,
        root: VirtualFile,
        specs: List<String>,
    ): Map<String, Long> {
        if (specs.isEmpty()) return emptyMap()
        val handler =
            GitLineHandler(project, root, GitCommand.CAT_FILE).apply {
                setSilent(true)
                charset = Charsets.UTF_8
                addParameters("--batch-check=%(objecttype) %(objectsize)")
                setInputProcessor(GitHandlerInputProcessorUtil.writeLines(specs, "\n", Charsets.UTF_8, false))
            }
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) return emptyMap()
        return parseBatchCheckSizes(specs, result.output)
    }

    /** Size in bytes of the blob [spec] (`<revision>:<path>`), read with `cat-file -s`; null when it does not resolve. */
    private fun blobSize(
        project: Project,
        root: VirtualFile,
        spec: String,
    ): Long? {
        val handler =
            GitLineHandler(project, root, GitCommand.CAT_FILE).apply {
                setSilent(true)
                addParameters("-s", spec)
            }
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) return null
        return result.outputAsJoinedString.trim().toLongOrNull()
    }

    private companion object {
        const val BINARY_PROBE_BYTES = 8192
    }
}

private val BATCH_CHECK_TYPES = setOf("blob", "tree", "commit", "tag")

/**
 * Parses `git cat-file --batch-check='%(objecttype) %(objectsize)'` [output] lines paired with [specs].
 * Returns an empty map if the line count does not match [specs]. Missing or ambiguous entries are omitted.
 */
internal fun parseBatchCheckSizes(
    specs: List<String>,
    output: List<String>,
): Map<String, Long> {
    if (output.size != specs.size) return emptyMap()
    val result = HashMap<String, Long>(specs.size)
    for (i in specs.indices) {
        val parts = output[i].trim().split(' ')
        if (parts.size == 2 && parts[0] in BATCH_CHECK_TYPES) {
            parts[1].toLongOrNull()?.let { result[specs[i]] = it }
        }
    }
    return result
}
