package dev.insight.diff

import com.intellij.openapi.diagnostic.logger
import dev.insight.core.LatestRun
import dev.insight.core.describeFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive

private val LOG = logger<DiffReviewPreview>()

/**
 * The files of a comparison picked on the Start page before it is reviewed. It loads them apart from the review, whose notes,
 * chat and runs stay on their own comparison until the picked one starts. It does not follow edits. Call it on the UI thread,
 * where [scope] must run too.
 */
internal class DiffReviewPreview(
    private val scope: CoroutineScope,
    private val view: DiffReloadView,
    private val load: suspend (DiffLoad) -> ReviewSnapshot,
) {
    private val runs = LatestRun()
    private val includedPaths = linkedSetOf<String>()

    /** The comparison previewed; null while the page shows the review's own files. */
    var request: ReviewDiffRequest? = null
        private set

    /** The files of [request]; null until they load. */
    var snapshot: ReviewSnapshot? = null
        private set

    val isActive: Boolean get() = request != null

    /** Absolute paths of the untracked files to include when the review starts. */
    val included: Set<String> get() = includedPaths

    /** Previews [draft] unless it already shows, starting with the untracked files [include]d in the review. */
    fun show(
        draft: ReviewDiffRequest,
        include: Set<String>,
    ) {
        if (request == draft) return
        if (!isActive) includedPaths += include
        request = draft
        snapshot = null
        refresh()
    }

    /** Includes the untracked [file] once the review starts, or leaves it out again. */
    fun include(
        file: UntrackedFile,
        selected: Boolean,
    ) {
        if (selected) includedPaths += file.absolutePath else includedPaths -= file.absolutePath
        refresh()
    }

    /** Loads the files again. */
    fun refresh() {
        val request = request ?: return
        val run = runs.begin()
        val input = DiffLoad(includedPaths.toSet(), request, snapshot?.files.orEmpty(), ReviewReadMemo())
        view.showStatus("Loading ${request.mode.title.lowercase()}…")
        view.loadingStarted()
        run.launch(scope) {
            try {
                ensureActive()
                val loaded = load(input)
                if (!run.isCurrent) return@launch
                snapshot = loaded
                val workingTree = request.mode.usesWorkingTree
                if (workingTree) includedPaths.retainAll(loaded.untracked.mapTo(hashSetOf()) { it.absolutePath })
                view.showFiles()
                view.showStatus(diffLoadedText(loaded, workingTree, includedPaths, removedNotes = 0))
            } catch (e: CancellationException) {
                ensureActive()
                if (run.isCurrent) view.showStatus("Diff loading cancelled. Refresh to retry.")
                throw e
            } catch (e: Exception) {
                // Expected while a revision is being typed, so it only shows in the page.
                LOG.info("Could not preview ${request.mode}", e)
                if (run.isCurrent) {
                    // The files of the comparison before it must not pass for those of this one.
                    snapshot = null
                    view.showFiles()
                    view.showStatus("Could not load diff: ${describeFailure(e)}")
                }
            } finally {
                if (run.finish()) view.loadingEnded()
            }
        }
    }

    /** Ends the preview and forgets its files; false when there was none. */
    fun close(): Boolean {
        if (!isActive) return false
        runs.abandon()
        request = null
        snapshot = null
        includedPaths.clear()
        return true
    }
}
