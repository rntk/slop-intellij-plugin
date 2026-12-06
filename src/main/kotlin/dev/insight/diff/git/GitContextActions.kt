package dev.insight.diff.git

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.vcsUtil.VcsFileUtil
import com.intellij.vcsUtil.VcsUtil
import dev.insight.InsightBundle
import dev.insight.agent.codeScopeRoots
import dev.insight.context.ContextAction
import dev.insight.context.ContextKeys
import dev.insight.context.ContextRequest
import dev.insight.context.actions.GitTarget
import dev.insight.context.actions.canTargetGit
import dev.insight.context.actions.gitTargetList
import dev.insight.context.actions.gitTargets
import dev.insight.context.actions.report
import dev.insight.diff.REVIEW_CONTEXT_FILES
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.config.GitExecutableManager
import git4idea.config.GitVersion
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import java.io.File

private const val GIT_GROUP = "Edit"

/** The first Git with `--pathspec-from-file` for `git commit`. */
private val PATHSPEC_FILE_GIT = GitVersion(2, 25, 0, 0)

private fun ContextRequest.gitTargets(): List<GitTarget> =
    gitTargets(
        context,
        data[ContextKeys.LINKED_FILES].orEmpty(),
        data[REVIEW_CONTEXT_FILES] ?: listOfNotNull(data[ContextKeys.REVIEW_FILE]),
    )

/** Cheap: checks only the scope and that the project has a Git repository at all; files are resolved when the action runs. */
private fun ContextRequest.canUseGit(): Boolean =
    canTargetGit(context, data[ContextKeys.REVIEW_FILE] ?: data[REVIEW_CONTEXT_FILES]?.firstOrNull()) &&
        GitRepositoryManager.getInstance(project).repositories.isNotEmpty()

/** Stages every file of the picked scope, such as all files of a topic or group, with `git add -A`. */
internal class GitStageContextAction : ContextAction {
    override val id = "git.stage"
    override val title get() = InsightBundle.message("context.action.git.stage")
    override val group = GIT_GROUP
    override val order = 10

    override fun isAvailable(request: ContextRequest) = request.canUseGit()

    override fun perform(request: ContextRequest) {
        val targets = request.gitTargets()
        if (targets.isEmpty()) return
        val project = request.project
        FileDocumentManager.getInstance().saveAllDocuments()
        runGit(
            project,
            InsightBundle.message("context.action.git.stage.progress", targets.size),
            targets,
            done = { files, _ -> InsightBundle.message("context.action.git.stage.done", files) },
        ) { repository, paths -> stage(project, repository, paths) }
    }
}

/** Stages and commits exactly the files of the picked scope; other staged changes stay staged and out of the commit. */
internal class GitCommitContextAction : ContextAction {
    override val id = "git.commit"
    override val title get() = InsightBundle.message("context.action.git.commit")
    override val group = GIT_GROUP
    override val order = 20

    override fun isAvailable(request: ContextRequest) = request.canUseGit()

    override fun perform(request: ContextRequest) {
        val targets = request.gitTargets()
        if (targets.isEmpty()) return
        val project = request.project
        val message =
            Messages
                .showMultilineInputDialog(
                    project,
                    InsightBundle.message("context.action.git.commit.prompt", targets.size, gitTargetList(targets)),
                    InsightBundle.message("context.action.git.commit.title"),
                    "",
                    null,
                    null,
                )?.trim()
        if (message.isNullOrEmpty()) return
        FileDocumentManager.getInstance().saveAllDocuments()
        runGit(
            project,
            InsightBundle.message("context.action.git.commit.progress", targets.size),
            targets,
            done = { files, repositories -> InsightBundle.message("context.action.git.commit.done", files, repositories) },
        ) { repository, paths ->
            requirePathspecFile(project)
            stage(project, repository, paths)
            commit(project, repository, paths, message)
        }
    }
}

/** The targets that lie in one [repository]: [files] counts picked files, while [paths] holds both names of a renamed file. */
private class RepositoryTargets(
    val repository: GitRepository,
) {
    var files = 0
    val paths = mutableListOf<FilePath>()
}

/**
 * Runs [work] in the background for each Git repository with its share of [targets], then refreshes VCS status and reports the
 * result. A repository that fails does not stop the others; the report names which succeeded and which failed, so the user knows
 * what is already staged or committed. [done] describes the files and repositories that succeeded. Files outside every repository
 * are left out and counted in the report.
 */
private fun runGit(
    project: Project,
    title: String,
    targets: List<GitTarget>,
    done: (files: Int, repositories: Int) -> String,
    work: (GitRepository, List<FilePath>) -> Unit,
) {
    object : Task.Backgroundable(project, title, true) {
        override fun run(indicator: ProgressIndicator) {
            // A relative path is found under the project roots, which needs read access; Git itself runs outside the lock.
            val resolved =
                ReadAction.compute<List<List<String>>, RuntimeException> {
                    targets.map { listOfNotNull(absolutePath(project, it), it.previousAbsolutePath) }
                }
            val (groups, outside) = groupByRepository(project, resolved)
            val succeeded = mutableListOf<RepositoryTargets>()
            val failed = mutableListOf<Pair<RepositoryTargets, String>>()
            try {
                for (group in groups) {
                    indicator.checkCanceled()
                    try {
                        work(group.repository, group.paths)
                        succeeded += group
                    } catch (e: VcsException) {
                        failed += group to e.message.orEmpty()
                    }
                }
            } finally {
                VcsDirtyScopeManager.getInstance(project).filePathsDirty(groups.flatMap { it.paths }, null)
                groups.forEach { it.repository.update() }
            }
            val skipped = if (outside == 0) null else InsightBundle.message("context.action.git.outside", outside)
            when {
                groups.isEmpty() -> notifyError(project, title, listOf(InsightBundle.message("context.action.git.no.repository")))
                failed.isEmpty() ->
                    report(
                        project,
                        listOfNotNull(done(succeeded.sumOf { it.files }, succeeded.size), skipped).joinToString(" "),
                    )
                else ->
                    notifyError(
                        project,
                        title,
                        succeeded.map { "${it.repository.root.presentableUrl}: ${done(it.files, 1)}" } +
                            failed.map { (group, error) ->
                                "${group.repository.root.presentableUrl}: " +
                                    InsightBundle.message("context.action.git.failed", group.files, error)
                            } + listOfNotNull(skipped),
                    )
            }
        }
    }.queue()
}

private fun notifyError(
    project: Project,
    title: String,
    lines: List<String>,
) {
    NotificationGroupManager
        .getInstance()
        .getNotificationGroup("Insight Workbench")
        .createNotification(title, lines.joinToString("<br>") { StringUtil.escapeXmlEntities(it) }, NotificationType.ERROR)
        .notify(project)
}

/** The [resolved] absolute paths of each target under the Git repository that holds it, and how many targets lie outside every repository. */
private fun groupByRepository(
    project: Project,
    resolved: List<List<String>>,
): Pair<List<RepositoryTargets>, Int> {
    val manager = GitRepositoryManager.getInstance(project)
    val result = LinkedHashMap<GitRepository, RepositoryTargets>()
    var outside = 0
    for (absolute in resolved) {
        val paths = absolute.map { VcsUtil.getFilePath(it, File(it).isDirectory) }
        val repository = paths.firstNotNullOfOrNull { manager.getRepositoryForFile(it) }
        if (repository == null) {
            outside++
            continue
        }
        val group = result.getOrPut(repository) { RepositoryTargets(repository) }
        group.files++
        group.paths += paths
    }
    return result.values.toList() to outside
}

/** The host's absolute path of [target], else the path under the project root that holds it, else under the project directory. Needs read access. */
private fun absolutePath(
    project: Project,
    target: GitTarget,
): String? =
    target.absolutePath
        ?: codeScopeRoots(project).firstNotNullOfOrNull { it.findFileByRelativePath(target.path) }?.path
        ?: project.basePath?.let { "$it/${target.path}" }

/** A handler that takes every path literally, so a picked `a[1]` never also matches `a1`. */
private fun gitHandler(
    project: Project,
    repository: GitRepository,
    command: GitCommand,
): GitLineHandler = GitLineHandler(project, repository.root, command).apply { addCustomEnvironmentVariable("GIT_LITERAL_PATHSPECS", "1") }

/**
 * Stages new, modified and deleted files with `git add -A`. A path gone from disk, such as the old name of a rename or a deletion,
 * is removed from the index with `git rm --cached` instead, which accepts a path already removed there, as after `git mv`.
 */
private fun stage(
    project: Project,
    repository: GitRepository,
    paths: List<FilePath>,
) {
    val (present, missing) = paths.partition { it.ioFile.exists() }
    runChunked(project, repository, GitCommand.ADD, listOf("-A"), present)
    runChunked(project, repository, GitCommand.RM, listOf("--cached", "-r", "--quiet", "--ignore-unmatch"), missing)
}

/** Runs [command] with [options] on [paths], in as many calls as the command-line length needs; each call is idempotent. */
private fun runChunked(
    project: Project,
    repository: GitRepository,
    command: GitCommand,
    options: List<String>,
    paths: List<FilePath>,
) {
    if (paths.isEmpty()) return
    for (chunk in VcsFileUtil.chunkPaths(repository.root, paths)) {
        val handler = gitHandler(project, repository, command)
        handler.addParameters(options)
        handler.endOptions()
        handler.addParameters(chunk)
        Git.getInstance().runCommand(handler).throwOnError()
    }
}

private fun requirePathspecFile(project: Project) {
    val version = GitExecutableManager.getInstance().getVersion(project)
    if (!version.isNull && !version.isLaterOrEqual(PATHSPEC_FILE_GIT)) {
        throw VcsException(InsightBundle.message("context.action.git.commit.old.git", version.presentation, PATHSPEC_FILE_GIT.presentation))
    }
}

/**
 * Commits only [paths]: `git commit --only` with paths takes just those files, leaving other staged changes for later. The paths go
 * through a NUL-delimited pathspec file, so any number of them makes one commit without reaching the command-line length limit.
 */
private fun commit(
    project: Project,
    repository: GitRepository,
    paths: List<FilePath>,
    message: String,
) {
    val pathspec = FileUtil.createTempFile("insight-commit-paths", ".txt", true)
    try {
        pathspec.writeBytes(
            VcsFileUtil.toRelativePaths(repository.root, paths).joinToString("") { "$it\u0000" }.toByteArray(Charsets.UTF_8),
        )
        val handler = gitHandler(project, repository, GitCommand.COMMIT)
        handler.addParameters("--only", "-m", message, "--pathspec-from-file=${pathspec.path}", "--pathspec-file-nul")
        Git.getInstance().runCommand(handler).throwOnError()
    } finally {
        FileUtil.delete(pathspec)
    }
}
