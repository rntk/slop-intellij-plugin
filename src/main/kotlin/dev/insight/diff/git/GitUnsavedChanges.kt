package dev.insight.diff.git

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcsUtil.VcsFileUtil
import com.intellij.vcsUtil.VcsUtil
import git4idea.GitContentRevision
import git4idea.GitRevisionNumber
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler

/**
 * Changes for tracked files of [root] that differ from [before] only in an unsaved editor. Git sees disk content, so
 * `git diff` against the working tree misses them. [listedPaths] are the absolute paths the diff already reports.
 * Untracked files stay out. Runs Git, so call it off the EDT.
 */
internal fun unsavedTrackedChanges(
    project: Project,
    root: VirtualFile,
    before: String,
    listedPaths: Set<String>,
): List<Change> {
    fun handler(
        command: GitCommand,
        vararg args: String,
    ): GitLineHandler {
        val handler = GitLineHandler(project, root, command)
        handler.setSilent(true)
        handler.addParameters(*args)
        return handler
    }
    val documents = FileDocumentManager.getInstance()
    val candidates =
        documents.unsavedDocuments
            .mapNotNull { document ->
                val file = documents.getFile(document) ?: return@mapNotNull null
                if (file.path in listedPaths || ProjectLevelVcsManager.getInstance(project).getVcsRootFor(file) != root) {
                    return@mapNotNull null
                }
                val relative = VfsUtilCore.getRelativePath(file, root) ?: return@mapNotNull null
                relative to file
            }.toMap()
    val result = mutableListOf<Change>()
    // Batch the probes so a refresh doesn't launch two Git processes per unsaved editor.
    // Chunk only at the platform command-line limit, and keep filenames literal and NUL-delimited.
    for (paths in VcsFileUtil.chunkArguments(candidates.keys.toList())) {
        fun listedPaths(
            command: GitCommand,
            vararg args: String,
        ): Set<String> {
            val probe = handler(command, *args, "--")
            probe.addCustomEnvironmentVariable("GIT_LITERAL_PATHSPECS", "1")
            probe.addParameters(paths)
            return Git
                .getInstance()
                .runCommand(probe)
                .getOutputOrThrow()
                .split('\u0000')
                .filterTo(hashSetOf()) { it.isNotEmpty() }
        }
        val tracked = listedPaths(GitCommand.LS_FILES, "--cached", "-z")
        if (tracked.isEmpty()) continue // Untracked files remain opt-in, and ignored files stay out.
        val atBase = listedPaths(GitCommand.LS_TREE, "-r", "--name-only", "-z", before)
        for (relative in paths.filter { it in tracked }) {
            val path = VcsUtil.getFilePath(candidates.getValue(relative))
            val old = if (relative in atBase) GitContentRevision.createRevision(path, GitRevisionNumber(before), project) else null
            result += Change(old, CurrentContentRevision.create(path))
        }
    }
    return result
}
