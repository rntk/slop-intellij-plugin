package dev.insight.diff.git

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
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
import dev.insight.context.actions.gitTargetList
import dev.insight.context.actions.gitTargets
import dev.insight.context.actions.report
import dev.insight.diff.REVIEW_CONTEXT_FILES
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import java.io.File

private const val GIT_GROUP = "Edit"

private fun ContextRequest.gitTargets(): List<GitTarget> = gitTargets(
    context,
    data[ContextKeys.LINKED_FILES].orEmpty(),
    data[REVIEW_CONTEXT_FILES] ?: listOfNotNull(data[ContextKeys.REVIEW_FILE]),
)

/** Cheap: only checks the scope and that the project has a Git repository at all. */
private fun ContextRequest.canUseGit(): Boolean =
    gitTargets().isNotEmpty() && GitRepositoryManager.getInstance(project).repositories.isNotEmpty()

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
        runGit(project, InsightBundle.message("context.action.git.stage.progress", targets.size), targets) { byRepository ->
            byRepository.forEach { (repository, paths) -> stage(project, repository, paths) }
            InsightBundle.message("context.action.git.stage.done", targets.size)
        }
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
        val message = Messages.showMultilineInputDialog(
            project,
            InsightBundle.message("context.action.git.commit.prompt", targets.size, gitTargetList(targets)),
            InsightBundle.message("context.action.git.commit.title"),
            "", null, null,
        )?.trim()
        if (message.isNullOrEmpty()) return
        FileDocumentManager.getInstance().saveAllDocuments()
        runGit(project, InsightBundle.message("context.action.git.commit.progress", targets.size), targets) { byRepository ->
            byRepository.forEach { (repository, paths) ->
                stage(project, repository, paths)
                commit(project, repository, paths, message)
            }
            InsightBundle.message("context.action.git.commit.done", targets.size, byRepository.size)
        }
    }
}

/**
 * Runs [work] in the background with [targets] grouped by their Git repository, then refreshes VCS status and reports its result, or
 * the error, to the user. Files outside every repository are left out and counted in the report.
 */
private fun runGit(project: Project, title: String, targets: List<GitTarget>, work: (Map<GitRepository, List<FilePath>>) -> String) {
    object : Task.Backgroundable(project, title, true) {
        override fun run(indicator: ProgressIndicator) {
            val (byRepository, outside) = groupByRepository(project, targets)
            try {
                if (byRepository.isEmpty()) throw VcsException(InsightBundle.message("context.action.git.no.repository"))
                val done = work(byRepository)
                report(project, if (outside == 0) done else done + " " + InsightBundle.message("context.action.git.outside", outside))
            } catch (e: VcsException) {
                NotificationGroupManager.getInstance().getNotificationGroup("Insight Workbench")
                    .createNotification(title, e.message.orEmpty(), NotificationType.ERROR)
                    .notify(project)
            } finally {
                VcsDirtyScopeManager.getInstance(project).filePathsDirty(byRepository.values.flatten(), null)
                byRepository.keys.forEach { it.update() }
            }
        }
    }.queue()
}

/** [targets] as file paths under the Git repository that holds each, and how many lie outside every repository. */
private fun groupByRepository(project: Project, targets: List<GitTarget>): Pair<Map<GitRepository, List<FilePath>>, Int> {
    val manager = GitRepositoryManager.getInstance(project)
    val result = LinkedHashMap<GitRepository, MutableList<FilePath>>()
    var outside = 0
    for (target in targets) {
        val paths = listOfNotNull(absolutePath(project, target), target.previousAbsolutePath)
            .map { VcsUtil.getFilePath(it, File(it).isDirectory) }
        val repository = paths.firstNotNullOfOrNull { manager.getRepositoryForFile(it) }
        if (repository == null) {
            outside++
            continue
        }
        result.getOrPut(repository) { mutableListOf() } += paths
    }
    return result to outside
}

/** The host's absolute path of [target], else the path under the project root that holds it, else under the project directory. */
private fun absolutePath(project: Project, target: GitTarget): String? =
    target.absolutePath
        ?: codeScopeRoots(project).firstNotNullOfOrNull { it.findFileByRelativePath(target.path) }?.path
        ?: project.basePath?.let { "$it/${target.path}" }

/** `git add -A` so new, modified, deleted and renamed files are all staged. */
private fun stage(project: Project, repository: GitRepository, paths: List<FilePath>) {
    for (chunk in VcsFileUtil.chunkPaths(repository.root, paths)) {
        val handler = GitLineHandler(project, repository.root, GitCommand.ADD)
        handler.addParameters("-A")
        handler.endOptions()
        handler.addParameters(chunk)
        Git.getInstance().runCommand(handler).throwOnError()
    }
}

/** Commits only [paths]: `git commit` with paths takes just those files, leaving other staged changes for later. */
private fun commit(project: Project, repository: GitRepository, paths: List<FilePath>, message: String) {
    val handler = GitLineHandler(project, repository.root, GitCommand.COMMIT)
    handler.addParameters("--only", "-m", message)
    handler.endOptions()
    handler.addParameters(VcsFileUtil.toRelativePaths(repository.root, paths))
    Git.getInstance().runCommand(handler).throwOnError()
}
