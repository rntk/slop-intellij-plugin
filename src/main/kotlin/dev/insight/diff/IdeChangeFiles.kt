package dev.insight.diff

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.BinaryContentRevision
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import dev.insight.agent.ProjectDataPaths
import dev.insight.agent.ProjectSandbox
import dev.insight.callgraph.DiffService
import dev.insight.core.ProjectPaths
import dev.insight.core.readSynchronously
import dev.insight.review.reviewFingerprint

private val LOG = logger<IdeChangeFilesLog>()

private object IdeChangeFilesLog

/** The most changes an IDE selection is read into, so a large commit does not stall the picker. */
internal const val MAX_IDE_CHANGES = 200

/** Above this many characters per side, a change is listed without its diff. */
private const val MAX_IDE_CHANGE_TEXT = 1_000_000

/**
 * The review files of IDE [changes] selected in a VCS view, such as the Commit tool window or a commit in the Git log. Reads
 * revision contents, which may run VCS commands: call it on a background thread outside a read action. Directories, plugin data,
 * files [ProjectSandbox] withholds (outside the project directory, behind symlinks that leave it, credentials) and changes past
 * [MAX_IDE_CHANGES] are skipped.
 */
internal fun reviewFilesOfChanges(
    project: Project,
    changes: List<Change>,
    sandbox: ProjectSandbox = ProjectSandbox(project),
): List<ReviewFile> {
    val roots = ProjectPaths.rootPaths(project)
    val denial = sandbox.pathLocationDenials()
    return changes
        .asSequence()
        .filter { change ->
            val revision = change.afterRevision ?: change.beforeRevision
            revision != null &&
                !revision.file.isDirectory &&
                !ProjectDataPaths.isInternal(revision.file.path) &&
                !withholdsChange(denial, change.beforeRevision, change.afterRevision, change.afterRevision is CurrentContentRevision)
        }.take(MAX_IDE_CHANGES)
        .map { change ->
            ProgressManager.checkCanceled()
            ideChangeFile(project, change, roots)
        }.toList()
}

/**
 * Whether a change must stay out of a review: a side outside the project directory or naming credentials, or a working-tree
 * after-side whose real path leaves the project. Git objects store a symlink as its link text, so only disk reads follow it.
 * [denial] comes from [ProjectSandbox.pathLocationDenials], so the project directory is resolved once for many changes.
 */
internal fun withholdsChange(
    denial: (path: String, onDisk: Boolean) -> String?,
    before: ContentRevision?,
    after: ContentRevision?,
    workingTree: Boolean,
): Boolean =
    before != null &&
        denial(before.file.path, false) != null ||
        after != null &&
        denial(after.file.path, workingTree) != null

private fun ideChangeFile(
    project: Project,
    change: Change,
    roots: List<String>,
): ReviewFile {
    val before = change.beforeRevision
    val after = change.afterRevision
    val path = (after ?: before)!!.file.path
    val previous = before?.file?.path?.takeIf { it != path }
    val status =
        when {
            before == null -> "added"
            after == null -> "deleted"
            previous != null -> "renamed"
            else -> "modified"
        }
    // A deletion has no after revision whether it is local or a commit's; only the local change list tells them apart.
    val workingTree = after is CurrentContentRevision || (after == null && isLocalDeletion(project, before!!))
    val old = if (before == null) "" else revisionText(before)
    val fresh =
        if (after == null) {
            ""
        } else if (after is CurrentContentRevision) {
            currentText(after)
        } else {
            revisionText(after)
        }
    val readable = old != null && fresh != null && old.length <= MAX_IDE_CHANGE_TEXT && fresh.length <= MAX_IDE_CHANGE_TEXT
    val patch =
        if (readable) {
            reviewPatch(old!!, fresh!!, DiffService.lineChanges(old, fresh))
        } else {
            "[Diff content unavailable: binary, unreadable, or over the text size limit.]"
        }
    val relativePath = ProjectPaths.relativeToRoots(path, roots)
    val previousPath = previous?.let { ProjectPaths.relativeToRoots(it, roots) }
    val beforeLabel = before?.revisionNumber?.asString()?.take(12) ?: "Before"
    val afterLabel = if (workingTree) "Working tree" else after?.revisionNumber?.asString()?.take(12) ?: "After"
    return ReviewFile(
        relativePath,
        path,
        previousPath,
        status,
        patch,
        reviewFingerprint(relativePath, previousPath.orEmpty(), status, old ?: "[unavailable]", fresh ?: "[unavailable]", beforeLabel),
        old.takeIf { readable },
        fresh.takeIf { readable },
        beforeLabel,
        afterLabel,
        workingTree,
    )
}

/** Whether the deletion of [before] is an uncommitted change in the working tree rather than one a commit made. */
private fun isLocalDeletion(
    project: Project,
    before: ContentRevision,
): Boolean {
    val local = ChangeListManager.getInstance(project).getChange(before.file) ?: return false
    return local.afterRevision == null && local.beforeRevision?.revisionNumber == before.revisionNumber
}

/** The working copy as the user sees it, unsaved edits included. */
private fun currentText(revision: ContentRevision): String? {
    val virtual = revision.file.virtualFile
    if (virtual != null) {
        if (virtual.fileType.isBinary) return null
        readSynchronously {
            FileDocumentManager
                .getInstance()
                .getCachedDocument(virtual)
                ?.immutableCharSequence
                ?.toString()
        }?.let { return StringUtil.convertLineSeparators(it) }
    }
    return revisionText(revision)
}

private fun revisionText(revision: ContentRevision): String? {
    if (revision is BinaryContentRevision || revision.file.fileType.isBinary) return null
    return try {
        revision.content?.let(StringUtil::convertLineSeparators)
    } catch (e: VcsException) {
        LOG.warn("Could not read revision content of ${revision.file.path}", e)
        null
    }
}
