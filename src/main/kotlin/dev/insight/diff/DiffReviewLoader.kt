package dev.insight.diff

import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.BinaryContentRevision
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.agent.ProjectDataPaths
import dev.insight.agent.ProjectSandbox
import dev.insight.callgraph.DiffService
import dev.insight.core.ProjectPaths
import dev.insight.review.reviewFingerprint
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

private val LOG = logger<DiffReviewLoader>()

/** Runs on IO. Inclusion of untracked files is review-local and never changes the VCS index. */
internal class DiffReviewLoader(
    private val project: Project,
    private val sandbox: ProjectSandbox = ProjectSandbox(project),
) {
    /**
     * [previous] are the review's current files: a file whose evidence is unchanged comes back as the same instance, so a
     * no-op reload skips its line diff and keeps the review's identity-keyed caches.
     */
    suspend fun load(
        includedUntracked: Set<String>,
        request: ReviewDiffRequest = ReviewDiffRequest(),
        previous: List<ReviewFile> = emptyList(),
    ): ReviewSnapshot {
        val reusable = previous.associateBy { it.absolutePath }
        val selected = request.validated()
        val manager = ChangeListManager.getInstance(project)
        val loaded =
            if (selected.mode == ReviewDiffMode.LOCAL) {
                null
            } else {
                ReviewDiffProvider.EP_NAME.extensionList.firstNotNullOfOrNull { it.changes(project, selected) }
                    ?: throw VcsException("The selected Git repository is unavailable. Enable the Git plugin and choose a repository.")
            }
        val comparison = loaded?.comparison ?: ReviewComparison()
        // Resolve the project directory once per load instead of for every change and file.
        val pathDenial = sandbox.pathLocationDenials()
        val fileDenial = sandbox.locationDenials(fresh = true)
        val changes =
            (loaded?.changes?.toList() ?: manager.allChanges.toList()).mapNotNull { change ->
                val before = change.beforeRevision?.takeUnless { ProjectDataPaths.isInternal(it.file.path) }
                val after = change.afterRevision?.takeUnless { ProjectDataPaths.isInternal(it.file.path) }
                if ((before == null && after == null) ||
                    withholdsChange(pathDenial, before, after, selected.mode.usesWorkingTree)
                ) {
                    null
                } else {
                    before to after
                }
            }
        val tracked = changes.mapNotNullTo(hashSetOf()) { (before, after) -> (after ?: before)?.file?.path }
        val untrackedPaths = if (selected.mode.usesWorkingTree) loaded?.untrackedPaths ?: manager.unversionedFilesPaths else emptyList()
        val untracked =
            untrackedPaths
                .mapNotNull { path ->
                    path.virtualFile?.takeIf {
                        !it.isDirectory &&
                            it.path !in tracked &&
                            !ProjectDataPaths.isInternal(it.path) &&
                            fileDenial(it) == null &&
                            (
                                selected.repository == null ||
                                    ProjectLevelVcsManager.getInstance(project).getVcsRootFor(it)?.path == selected.repository
                            )
                    }
                }.distinctBy { it.path }
        val roots = ProjectPaths.rootPathsSuspending(project)
        val files =
            changes
                .mapNotNull { (before, after) ->
                    currentCoroutineContext().ensureActive()
                    if ((after ?: before)?.file?.isDirectory == true) return@mapNotNull null
                    val path = (after ?: before)?.file?.path ?: return@mapNotNull null
                    val previous = before?.file?.path?.takeIf { it != path }
                    val status =
                        when {
                            before == null -> "added"
                            after == null -> "deleted"
                            previous != null -> "renamed"
                            else -> "modified"
                        }
                    val old = if (before == null) "" else revisionText(before)
                    val fresh =
                        if (after == null) {
                            ""
                        } else if (selected.mode.usesWorkingTree) {
                            workingText(fileDenial, after.file.virtualFile) { revisionText(after) }
                        } else {
                            revisionText(after)
                        }
                    val virtual = after?.file?.virtualFile
                    file(
                        path,
                        previous,
                        status,
                        old,
                        fresh,
                        "${before?.revisionNumber?.asString()}:${after?.revisionNumber?.asString()}" +
                            if (selected.mode.usesWorkingTree) ":${diskVersion(virtual)}" else "",
                        comparison,
                        roots,
                        reusable,
                    )
                }.toMutableList()
        for (virtual in untracked.filter { it.path in includedUntracked }) {
            currentCoroutineContext().ensureActive()
            files +=
                file(
                    virtual.path,
                    null,
                    "untracked",
                    "",
                    workingText(fileDenial, virtual) { StringUtil.convertLineSeparators(VfsUtilCore.loadText(virtual)) },
                    diskVersion(virtual),
                    comparison,
                    roots,
                    reusable,
                )
        }
        return ReviewSnapshot(
            files.sortedBy {
                it.path
            },
            untracked.map { UntrackedFile(ProjectPaths.relativeToRoots(it.path, roots), it.path) }.sortedBy { it.path },
            comparison,
        )
    }

    private fun revisionText(revision: ContentRevision): String? {
        if (revision is BinaryContentRevision || revision.file.fileType.isBinary) return null
        return try {
            revision.content?.let(StringUtil::convertLineSeparators)
        } catch (
            e: VcsException,
        ) {
            LOG.warn("Could not read revision content of ${revision.file.path}", e)
            null
        }
    }

    /**
     * Stands in for unreadable content. The disk time and length survive a restart, unlike the session-local modification
     * stamp; an unsaved edit is not on disk yet, so only then the document's stamp is added.
     */
    private suspend fun diskVersion(file: VirtualFile?): String =
        if (file == null) {
            ""
        } else {
            readAction {
                val document = FileDocumentManager.getInstance().getCachedDocument(file)
                "${file.timeStamp}:${file.length}" +
                    if (document != null &&
                        FileDocumentManager.getInstance().isDocumentUnsaved(document)
                    ) {
                        ":unsaved:${document.modificationStamp}"
                    } else {
                        ""
                    }
            }
        }

    /** Text of the working-tree [file]; null when [denial] withholds it, checked on disk right before reading. */
    private suspend fun workingText(
        denial: (VirtualFile) -> String?,
        file: VirtualFile?,
        fallback: () -> String?,
    ): String? {
        if (file != null && denial(file) != null) return null
        if (file != null) {
            if (file.fileType.isBinary || file.length > MAX_TEXT) return null
            readAction {
                FileDocumentManager
                    .getInstance()
                    .getCachedDocument(file)
                    ?.immutableCharSequence
                    ?.toString()
            }?.let { return StringUtil.convertLineSeparators(it) }
        }
        return try {
            fallback()
        } catch (e: IOException) {
            LOG.warn("Could not read working text of ${file?.path}", e)
            null
        }
    }

    private fun file(
        path: String,
        previous: String?,
        status: String,
        before: String?,
        after: String?,
        unavailableVersion: String,
        comparison: ReviewComparison,
        roots: List<String>,
        reusable: Map<String, ReviewFile>,
    ): ReviewFile {
        val readable = before != null && after != null && before.length <= MAX_TEXT && after.length <= MAX_TEXT
        val relativePath = ProjectPaths.relativeToRoots(path, roots)
        val previousPath = previous?.let { ProjectPaths.relativeToRoots(it, roots) }
        // Project-relative paths and stable versions only, so the key, and every result saved under it, survives a restart.
        val fingerprint =
            reviewFingerprint(
                relativePath,
                previousPath.orEmpty(),
                status,
                before ?: "[unavailable]",
                after ?: "[unavailable]",
                if (readable) "" else unavailableVersion,
            )
        // The fingerprint covers both sides' text, so an equal one means an equal patch.
        reusable[path]
            ?.takeIf {
                it.fingerprint == fingerprint &&
                    it.path == relativePath &&
                    it.previousPath == previousPath &&
                    it.status == status &&
                    it.beforeLabel == comparison.beforeLabel &&
                    it.afterLabel == comparison.afterLabel &&
                    it.workingTree == comparison.request.mode.usesWorkingTree
            }?.let { return it }
        val patch =
            if (readable) {
                reviewPatch(before, after, DiffService.lineChanges(before, after))
            } else {
                "[Diff content unavailable: binary, unreadable, or over the text size limit ($MAX_TEXT bytes/characters per side).]"
            }
        return ReviewFile(
            relativePath,
            path,
            previousPath,
            status,
            patch,
            fingerprint,
            before.takeIf { readable },
            after.takeIf { readable },
            comparison.beforeLabel,
            comparison.afterLabel,
            comparison.request.mode.usesWorkingTree,
        )
    }

    companion object {
        private const val MAX_TEXT = 1_000_000
    }
}
