package dev.insight.diff

import com.intellij.openapi.diagnostic.logger
import dev.insight.core.LatestRun
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.model.ReviewFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import java.lang.ref.WeakReference

private val LOG = logger<DiffReviewReloader>()

/** The review a [DiffReviewReloader] keeps up to date. */
internal interface ReloadedReview {
    val snapshot: ReviewSnapshot

    /** Disables stale-data actions at once, cheaply enough for an event callback; [invalidate] follows after it. */
    fun markStale(paths: Set<String>)

    /** Disables stale-data actions, stops the review's work and redraws it; null [paths] concern the whole review. */
    fun invalidate(paths: Set<String>?)

    suspend fun preloadCache(request: ReviewDiffRequest)

    /** Moves to [snapshot]; returns how many outdated notes that removed. */
    fun update(snapshot: ReviewSnapshot): Int
}

/** Where a [DiffReviewReloader] shows its progress and the loaded files. */
internal interface DiffReloadView {
    fun showStatus(text: String)

    fun loadingStarted()

    fun loadingEnded()

    /** The latest load failed, after its status was shown. */
    fun loadFailed() = Unit

    /** Shows the files of the review's snapshot, for the reloader's request and included files. */
    fun showFiles()
}

/** The UI thread and the delay that joins a burst of edits into one reload. */
internal interface DiffReloadTiming {
    /** Runs [action] now on the UI thread, else later on it. */
    fun onUiThread(action: () -> Unit)

    /** Runs [action] on the UI thread after the current event, even when already there. */
    fun afterEvent(action: () -> Unit)

    fun restartDelay(action: () -> Unit)

    fun stopDelay()
}

/** What to load: [previousFiles] and [memo] let unchanged files be reused, the latter without reading them. */
internal class DiffLoad(
    val included: Set<String>,
    val request: ReviewDiffRequest,
    val previousFiles: List<ReviewFile>,
    val memo: ReviewReadMemo,
)

/**
 * Loads the diff the Start page asks for into the review, and again when its files change. Only the latest load counts; known
 * edits block the review until one succeeds. Call it on the UI thread, where [scope] must run too; only [localChangesUpdated]
 * and [edited] may be called from any thread.
 */
internal class DiffReviewReloader(
    private val scope: CoroutineScope,
    private val review: ReloadedReview,
    private val view: DiffReloadView,
    private val timing: DiffReloadTiming,
    /** Runs the action on the UI thread once the IDE's list of local changes is up to date. */
    private val afterLocalChanges: (() -> Unit) -> Unit,
    private val load: suspend (DiffLoad) -> ReviewSnapshot,
) {
    var request = ReviewDiffRequest()
        private set

    private val includedPaths = linkedSetOf<String>()

    /** Absolute paths of the untracked files to include. */
    val included: Set<String> get() = includedPaths

    /** Whether the review shows a captured diff rather than the Start page's comparison; see [pin]. */
    private var pinned = false
    private var disposed = false

    /** Whether the latest load gave no snapshot, so asking for the same comparison again retries it. */
    private var failed = false
    private val runs = LatestRun()

    /** Lets automatic refreshes skip reading unchanged files; an explicit refresh starts over and reads everything. */
    private var readMemo = ReviewReadMemo()

    /** The current snapshot's absolute paths, for the listeners; see [watches]. The snapshot is held weakly so it can't outlive a refresh. */
    @Volatile private var watched: Pair<WeakReference<ReviewSnapshot>, Set<String>>? = null

    /** Paths edited since the review last stopped and redrew; see [markStale]. */
    private val stalePaths = hashSetOf<String>()
    private var staleFlushQueued = false

    /** Whether the review is on the comparison [draft], loaded or not. */
    fun isOn(draft: ReviewDiffRequest) = !pinned && request == draft

    /** Whether the review already shows, or is loading, what [draft] asks for. */
    fun isCurrent(draft: ReviewDiffRequest) = isOn(draft) && !failed

    /**
     * Loads the comparison [draft] asks for, with the untracked files to [include] or else those included so far; throws
     * [IllegalArgumentException], changing nothing, when it is incomplete.
     */
    fun apply(
        draft: ReviewDiffRequest,
        include: Set<String>? = null,
    ) {
        request = draft.validated()
        include?.toSet()?.let {
            includedPaths.clear()
            includedPaths += it
        }
        pinned = false
        invalidate()
        refresh()
    }

    /** Includes the untracked [file] in the review, or leaves it out again. */
    fun include(
        file: UntrackedFile,
        selected: Boolean,
    ) {
        if (selected) includedPaths += file.absolutePath else includedPaths -= file.absolutePath
        pinned = false
        invalidate(setOf(file.path, file.absolutePath))
        refresh()
    }

    /** Reads everything again, as the user asked to. */
    fun reloadAll() {
        pinned = false
        invalidate()
        readMemo = ReviewReadMemo()
        if (request.mode.usesWorkingTree) afterLocalChanges(::refresh) else refresh()
    }

    /** Stops loading and ignores edits, as the review shows a captured diff until [apply], [include] or [reloadAll]. */
    fun pin() {
        timing.stopDelay()
        runs.stop()
        stalePaths.clear()
        pinned = true
    }

    /** The IDE updated its list of local changes. */
    fun localChangesUpdated() {
        if (request.mode.usesWorkingTree) scheduleRefresh()
    }

    /** The files at the absolute [paths] changed on disk or in the editor; read only when the review shows the working tree. */
    fun edited(paths: Sequence<String>) {
        if (!request.mode.usesWorkingTree) return
        val affected = paths.filterTo(hashSetOf(), ::watches)
        if (affected.isNotEmpty()) scheduleRefresh(affected)
    }

    /** Whether a listener event at [path] concerns the review; the snapshot's paths are cached per snapshot. */
    private fun watches(path: String): Boolean {
        if (path in includedPaths) return true
        val snapshot = review.snapshot
        val paths =
            watched?.takeIf { it.first.get() === snapshot }?.second
                ?: snapshot.files.mapTo(hashSetOf()) { it.absolutePath }.also { watched = WeakReference(snapshot) to it }
        return path in paths
    }

    /** Called from document and VFS callbacks: only marks data stale there, and coalesces the rest into one delayed [refresh]. */
    private fun scheduleRefresh(affectedPaths: Set<String>? = null) =
        timing.onUiThread {
            if (!disposed && !pinned) {
                affectedPaths?.let(::markStale)
                timing.restartDelay(::refresh)
            }
        }

    /**
     * Disables stale-data actions at once, cheaply enough for an event callback such as each keystroke. Stopping the
     * review's work and redrawing its canvas runs once per burst, after the callback, in [flushStale].
     */
    private fun markStale(affectedPaths: Set<String>) {
        review.markStale(affectedPaths)
        runs.stop()
        showLoadingStatus()
        stalePaths += affectedPaths
        if (!staleFlushQueued) {
            staleFlushQueued = true
            timing.afterEvent(::flushStale)
        }
    }

    private fun flushStale() {
        staleFlushQueued = false
        if (disposed || stalePaths.isEmpty()) return
        val paths = stalePaths.toSet()
        stalePaths.clear()
        review.invalidate(paths)
    }

    private fun invalidate(affectedPaths: Set<String>? = null) {
        review.invalidate(affectedPaths)
        runs.stop()
        showLoadingStatus()
    }

    private fun showLoadingStatus() = view.showStatus("Loading ${request.mode.title.lowercase()}…")

    fun refresh() {
        if (disposed || pinned) return
        // A review marked stale stops before the reload, so a newer snapshot never meets a later invalidation.
        flushStale()
        timing.stopDelay()
        val run = runs.begin()
        failed = false
        // Known edits, explicit refreshes and new requests already blocked the review (markStale/invalidate). A speculative
        // reload, such as after an unrelated VCS update, leaves the review's tools and saves running: update() stops them
        // only when the revision actually changes. The file trees and status show the panel's own loading state.
        showLoadingStatus()
        val input = DiffLoad(includedPaths.toSet(), request, review.snapshot.files, readMemo)
        view.loadingStarted()
        run.launch(scope) {
            try {
                ensureActive()
                runCatchingReported(LOG, "Could not load diff") {
                    val snapshot = load(input)
                    review.preloadCache(snapshot.comparison.request)
                    val removed = review.update(snapshot)
                    val workingTree = input.request.mode.usesWorkingTree
                    if (workingTree) includedPaths.retainAll(snapshot.untracked.mapTo(hashSetOf()) { it.absolutePath })
                    view.showFiles()
                    view.showStatus(diffLoadedText(snapshot, workingTree, includedPaths, removed))
                }.onFailure {
                    failed = true
                    view.showStatus("Could not load diff: ${describeFailure(it)}")
                    view.loadFailed()
                    // A blocked review stays blocked until a successful refresh; an unblocked one keeps its snapshot.
                }
            } catch (e: CancellationException) {
                ensureActive()
                failed = true
                view.showStatus("Diff loading cancelled. Refresh to retry.")
                throw e
            } finally {
                if (run.finish()) view.loadingEnded()
            }
        }
    }

    /** Stops reloading; cancelling [scope] ends a load under way. */
    fun dispose() {
        disposed = true
        timing.stopDelay()
    }
}
