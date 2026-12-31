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
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.agent.ProjectDataPaths
import dev.insight.agent.ProjectSandbox
import dev.insight.callgraph.DiffService
import dev.insight.core.ProjectPaths
import dev.insight.model.ReviewFile
import dev.insight.model.reviewFingerprint
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

private val LOG = logger<DiffReviewLoader>()

/**
 * Stands in for the unreadable content of a working-tree [file]; call it in a read action. The disk time and length survive a
 * restart, unlike the session-local modification stamp; an unsaved edit is not on disk yet, so only then the document's stamp
 * is added.
 */
internal fun unreadableVersion(file: VirtualFile): String {
    val documents = FileDocumentManager.getInstance()
    val unsaved = documents.getCachedDocument(file)?.takeIf(documents::isDocumentUnsaved)
    return "${file.timeStamp}:${file.length}" + unsaved?.let { ":unsaved:${it.modificationStamp}" }.orEmpty()
}

/** Runs on IO. Inclusion of untracked files is review-local and never changes the VCS index. */
internal class DiffReviewLoader(
    private val project: Project,
    private val sandbox: ProjectSandbox = ProjectSandbox(project),
    private val maxTotalText: Long = MAX_TOTAL_TEXT,
) {
    /** Before and after text a snapshot may still keep; files are charged in path order, so a reload decides alike. */
    private class TextBudget(
        private var left: Long,
    ) {
        fun fits(chars: Long) = chars <= left

        fun charge(chars: Long) {
            left -= chars
        }
    }

    /**
     * [previous] are the review's current files: a file whose evidence is unchanged comes back as the same instance, so a
     * no-op reload skips its line diff and keeps the review's identity-keyed caches. With [memo], kept by the caller between
     * loads, a file whose revisions and working-tree version did not move is not even read. Once the files' text reaches
     * [maxTotalText], a file that does not fit keeps only its patch.
     */
    suspend fun load(
        includedUntracked: Set<String>,
        request: ReviewDiffRequest = ReviewDiffRequest(),
        previous: List<ReviewFile> = emptyList(),
        memo: ReviewReadMemo? = null,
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
            (loaded?.changes?.toList() ?: manager.allChanges.toList())
                .mapNotNull { change ->
                    val before = change.beforeRevision?.takeUnless { ProjectDataPaths.isInternal(it.file.path) }
                    val after = change.afterRevision?.takeUnless { ProjectDataPaths.isInternal(it.file.path) }
                    if ((before == null && after == null) ||
                        withholdsChange(pathDenial, before, after, selected.mode.usesWorkingTree)
                    ) {
                        null
                    } else {
                        before to after
                    }
                }.sortedBy { (before, after) -> (after ?: before)?.file?.path }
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
        val budget = TextBudget(maxTotalText)
        var prefetchedSizes: Map<ContentRevision, Long>? = null

        fun sizesFrom(startIndex: Int): Map<ContentRevision, Long> =
            prefetchedSizes ?: run {
                val pending = mutableListOf<ContentRevision>()
                for (i in startIndex until changes.size) {
                    val (b, a) = changes[i]
                    if (b != null && b !is BinaryContentRevision && b !is CurrentContentRevision && !b.file.fileType.isBinary) {
                        pending += b
                    }
                    if (a != null && a !is BinaryContentRevision && a !is CurrentContentRevision && !a.file.fileType.isBinary) {
                        pending += a
                    }
                }
                revisionSizes(project, pending).also { prefetchedSizes = it }
            }

        val files =
            changes
                .mapIndexedNotNull { index, (before, after) ->
                    currentCoroutineContext().ensureActive()
                    if ((after ?: before)?.file?.isDirectory == true) return@mapIndexedNotNull null
                    val path = (after ?: before)?.file?.path ?: return@mapIndexedNotNull null
                    val previous = before?.file?.path?.takeIf { it != path }
                    val status =
                        when {
                            before == null -> "added"
                            after == null -> "deleted"
                            previous != null -> "renamed"
                            else -> "modified"
                        }
                    val virtual = after?.file?.virtualFile
                    // Taken before reading and compared after it: undoing an edit made in between restores the document's stamp,
                    // so the text read must not be remembered under a version it does not belong to.
                    val version = memo?.let { evidenceVersion(before, after, virtual, selected.mode.usesWorkingTree, fileDenial) }
                    unread(memo, version, path, previous, status, comparison, roots, reusable, budget)?.let { return@mapIndexedNotNull it }
                    val sizes = { sizesFrom(index) }
                    val old = if (before == null) "" else revisionText(before, sizes)
                    val fresh =
                        if (after == null) {
                            ""
                        } else if (selected.mode.usesWorkingTree) {
                            workingText(fileDenial, virtual) { revisionText(after, sizes) }
                        } else {
                            revisionText(after, sizes)
                        }
                    val readVersion =
                        version?.takeIf {
                            it == evidenceVersion(before, after, virtual, selected.mode.usesWorkingTree, fileDenial)
                        }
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
                        budget,
                    ).also { memo?.remember(path, readVersion, it, textSize(old, fresh)) }
                }.toMutableList()
        for (virtual in untracked.filter { it.path in includedUntracked }.sortedBy { it.path }) {
            currentCoroutineContext().ensureActive()
            val version = memo?.let { workingVersion(virtual, fileDenial) }
            val reused = unread(memo, version, virtual.path, null, "untracked", comparison, roots, reusable, budget)
            if (reused != null) {
                files += reused
                continue
            }
            val text = workingText(fileDenial, virtual) { StringUtil.convertLineSeparators(VfsUtilCore.loadText(virtual)) }
            val readVersion = version?.takeIf { it == workingVersion(virtual, fileDenial) }
            files +=
                file(
                    virtual.path,
                    null,
                    "untracked",
                    "",
                    text,
                    diskVersion(virtual),
                    comparison,
                    roots,
                    reusable,
                    budget,
                ).also { memo?.remember(virtual.path, readVersion, it, textSize("", text)) }
        }
        memo?.retain(files.mapTo(hashSetOf()) { it.absolutePath })
        return ReviewSnapshot(
            files.sortedBy {
                it.path
            },
            untracked.map { UntrackedFile(ProjectPaths.relativeToRoots(it.path, roots), it.path) }.sortedBy { it.path },
            comparison,
            loaded?.commits ?: ComparisonCommits.EMPTY,
        )
    }

    /** The reusable file at [path] when [memo] has it for the same [version], so neither side needs reading. */
    private fun unread(
        memo: ReviewReadMemo?,
        version: String?,
        path: String,
        previous: String?,
        status: String,
        comparison: ReviewComparison,
        roots: List<String>,
        reusable: Map<String, ReviewFile>,
        budget: TextBudget,
    ): ReviewFile? {
        val read = memo?.read(path, version) ?: return null
        val relativePath = ProjectPaths.relativeToRoots(path, roots)
        val previousPath = previous?.let { ProjectPaths.relativeToRoots(it, roots) }
        return reusable[path]
            ?.takeIf {
                // Whether its text fits may have changed with the other files; then it is read again.
                it.fingerprint == read.fingerprint &&
                    it.textOmitted != budget.fits(read.textChars) &&
                    it.isSameEvidence(relativePath, previousPath, status, comparison)
            }?.also { if (!it.textOmitted) budget.charge(read.textChars) }
    }

    private fun textSize(
        before: String?,
        after: String?,
    ): Long = (before?.length ?: 0).toLong() + (after?.length ?: 0)

    /** Identifies both sides' content without reading it; null when either side cannot be identified that way. */
    private suspend fun evidenceVersion(
        before: ContentRevision?,
        after: ContentRevision?,
        virtual: VirtualFile?,
        workingTree: Boolean,
        denial: (VirtualFile) -> String?,
    ): String? {
        val old = if (before == null) "" else commitVersion(before) ?: return null
        val fresh =
            when {
                after == null -> ""
                !workingTree -> commitVersion(after)
                after is CurrentContentRevision && virtual != null -> workingVersion(virtual, denial)
                else -> null
            } ?: return null
        return "$old|$fresh"
    }

    /** Only a full commit hash names fixed content; other revision numbers, such as the working tree's, may not. */
    private fun commitVersion(revision: ContentRevision): String? {
        if (revision is CurrentContentRevision) return null
        val number = revision.revisionNumber.asString()
        return if (COMMIT_HASH.matches(number)) "$number:${revision.file.path}:${revision.file.fileType.name}" else null
    }

    /**
     * Session-local version of the working-tree [file]; null when [denial] withholds it. The document's stamp counts only
     * while it differs from the file's: with unsaved edits, or until it reloads after an outside change. Merely opening or
     * collecting a document must not look like an edit.
     */
    private suspend fun workingVersion(
        file: VirtualFile,
        denial: (VirtualFile) -> String?,
    ): String? {
        if (denial(file) != null) return null
        return readAction {
            if (!file.isValid) return@readAction null
            val stamp = file.modificationStamp
            val document =
                FileDocumentManager
                    .getInstance()
                    .getCachedDocument(file)
                    ?.modificationStamp
                    ?.takeIf { it != stamp }
            "$stamp:${file.timeStamp}:${file.length}:${file.fileType.name}:$document"
        }
    }

    /** Text of [revision]; null when binary, unreadable, or known to be over [maxBytes] of [MAX_TEXT] before reading it. */
    private fun revisionText(
        revision: ContentRevision,
        sizes: () -> Map<ContentRevision, Long>,
    ): String? {
        if (revision is BinaryContentRevision || revision.file.fileType.isBinary) return null
        if (revisionExceeds(project, revision, maxBytes(MAX_TEXT), if (revision is CurrentContentRevision) null else sizes())) return null
        return try {
            revision.content?.let(StringUtil::convertLineSeparators)
        } catch (
            e: VcsException,
        ) {
            LOG.warn("Could not read revision content of ${revision.file.path}", e)
            null
        }
    }

    private suspend fun diskVersion(file: VirtualFile?): String = if (file == null) "" else readAction { unreadableVersion(file) }

    /** Text of the working-tree [file]; null when [denial] withholds it, checked on disk right before reading. */
    private suspend fun workingText(
        denial: (VirtualFile) -> String?,
        file: VirtualFile?,
        fallback: () -> String?,
    ): String? {
        if (file != null && denial(file) != null) return null
        if (file != null) {
            if (file.fileType.isBinary) return null
            readAction {
                FileDocumentManager
                    .getInstance()
                    .getCachedDocument(file)
                    ?.immutableCharSequence
            }?.let { return if (it.length > MAX_TEXT) null else StringUtil.convertLineSeparators(it.toString()) }
            // Checked only without a document: unsaved edits may have shortened a file that is large on disk.
            if (file.length > maxBytes(MAX_TEXT)) return null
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
        budget: TextBudget,
    ): ReviewFile {
        val readable = before != null && after != null && before.length <= MAX_TEXT && after.length <= MAX_TEXT
        val textChars = textSize(before, after)
        val keepText = readable && budget.fits(textChars)
        if (keepText) budget.charge(textChars)
        val relativePath = ProjectPaths.relativeToRoots(path, roots)
        val previousPath = previous?.let { ProjectPaths.relativeToRoots(it, roots) }
        // Project-relative paths and stable versions only, so the key, and every result saved under it, survives a restart.
        val contentFingerprint =
            reviewFingerprint(
                relativePath,
                previousPath.orEmpty(),
                status,
                before ?: "[unavailable]",
                after ?: "[unavailable]",
                if (readable) "" else unavailableVersion,
            )
        val textOmitted = readable && !keepText
        // Results that read the full text must not be shared with a patch-only version of the same file.
        val fingerprint = if (textOmitted) reviewFingerprint(contentFingerprint, "[text omitted]") else contentFingerprint
        // The fingerprint covers both sides' text, so an equal one means an equal patch.
        reusable[path]
            ?.takeIf {
                it.fingerprint == fingerprint && it.isSameEvidence(relativePath, previousPath, status, comparison)
            }?.let { return it }
        val patch =
            if (readable) {
                reviewPatch(before, after, DiffService.lineChanges(before, after))
            } else {
                "[Diff content unavailable: binary, unreadable, or over the text size limit ($MAX_TEXT characters per side).]"
            }
        return ReviewFile(
            relativePath,
            path,
            previousPath,
            status,
            patch,
            fingerprint,
            before.takeIf { keepText },
            after.takeIf { keepText },
            comparison.beforeLabel,
            comparison.afterLabel,
            comparison.request.mode.usesWorkingTree,
            textOmitted = textOmitted,
            fullTextFingerprint = contentFingerprint.takeIf { textOmitted },
        )
    }

    /** Whether everything but the content, which the fingerprint covers, is as loaded for [comparison]. */
    private fun ReviewFile.isSameEvidence(
        path: String,
        previousPath: String?,
        status: String,
        comparison: ReviewComparison,
    ): Boolean =
        this.path == path &&
            this.previousPath == previousPath &&
            this.status == status &&
            beforeLabel == comparison.beforeLabel &&
            afterLabel == comparison.afterLabel &&
            workingTree == comparison.request.mode.usesWorkingTree

    companion object {
        private const val MAX_TEXT = 1_000_000

        /** Characters of before and after text per snapshot: 50 to 100 MB of heap, depending on the encoding. */
        private const val MAX_TOTAL_TEXT = 50_000_000L
        private val COMMIT_HASH = Regex("[0-9a-fA-F]{40,64}")
    }
}
