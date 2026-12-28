package dev.insight.codereview

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.model.CodeScope
import dev.insight.model.CodeScopeListing
import dev.insight.model.CodeSnapshot
import dev.insight.review.ReviewPipeline
import dev.insight.review.ui.ReviewSourceLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.Timer
import javax.swing.tree.DefaultMutableTreeNode

private val LOG = logger<CodeScopeLoading>()

private const val REFRESH_DELAY_MS = 1_500

/** The review that [CodeScopeLoading] feeds: what it reviews moves with the loaded scope. */
internal interface CodeScopeReview {
    /** Whether it waits for its source; it runs nothing meanwhile. */
    val refreshing: Boolean

    /** How a view that needs the files loads them, while the scope has only been listed. */
    var sourceLoader: ReviewSourceLoader?

    /** Whether it shows exactly the files of [loaded], in the same scope, and is not reloading. */
    fun shows(loaded: CodeSnapshot): Boolean

    fun invalidate(stop: Boolean)

    /** Moves it to [loaded] and returns how many outdated notes that removed. */
    fun update(loaded: CodeSnapshot): Int

    /** Reads what is stored for [loaded], so that [update] need not wait for the disk. */
    suspend fun preload(loaded: CodeSnapshot)

    /** Runs [apply] once what is stored for [loaded] was read: at once if it was already. */
    fun initialize(
        loaded: CodeSnapshot,
        apply: () -> Unit,
    )

    fun schedule(pipelines: Set<ReviewPipeline>)

    fun dropScheduledPipelines()

    fun openViewAfterLoad()

    fun dropViewAfterLoad()

    /** Opens the Code wall on the loaded files of [target]. */
    fun openWall(
        loaded: CodeSnapshot,
        target: VirtualFile,
    )

    fun sourceLoadChanged()
}

/** Where [CodeScopeLoading] shows the scope and how reading it goes: the Start page. */
internal interface CodeScopeDisplay {
    fun showScope(scope: CodeScope)

    /** Shows [text] in the status line; a null [toolTip] keeps the previous one. */
    fun showStatus(
        text: String,
        toolTip: String? = text,
    )

    fun showLoading(loading: Boolean)

    fun showListing(
        listed: CodeScopeListing,
        files: DefaultMutableTreeNode,
    )

    fun showLoaded(
        loaded: CodeSnapshot,
        files: DefaultMutableTreeNode,
        removedNotes: Int,
    )

    /** The applied scope, its files, or whether they are being read changed. */
    fun updateControls()
}

/**
 * Reads the scope chosen on the Start page, first as a fast listing and in full once the review needs its files, and
 * reads it again after a file under it changes on disk. The active review may be on another scope than the one previewed;
 * its files are then followed on their own, and it is restored when the load that should replace it fails or is cancelled.
 *
 * Confined to the EDT, to which [coroutines] must dispatch; only [affectedBy] may be called from any thread.
 */
internal class CodeScopeLoading(
    private val coroutines: CoroutineScope,
    private val reader: CodeScopeReader,
    private val review: CodeScopeReview,
    private val display: CodeScopeDisplay,
    private val isInContent: (VirtualFile) -> Boolean,
    /** Makes the one-shot timer that waits for further edits before it runs the action. */
    newTimer: (action: () -> Unit) -> Timer = { action -> Timer(REFRESH_DELAY_MS) { action() }.apply { isRepeats = false } },
) {
    private var pendingWall: VirtualFile? = null
    private val pendingScopePipelines = linkedSetOf<ReviewPipeline>()
    private var disposed = false
    private var refreshJob: Job? = null
    private var fullLoadRequested = false
    private var activeRefreshJob: Job? = null
    private var activeRefreshPending = false

    /** The applied folder; null until one is valid. */
    var scope: CodeScope? = null
        private set

    /** The fast VFS listing of [scope] shown on the Start page before file contents are loaded. */
    var listing: CodeScopeListing? = null
        private set

    /** The active review, which may differ from the scope being previewed. */
    var snapshot: CodeSnapshot? = null
        private set

    @Volatile private var selectedWatch: CodeScopeWatch? = null

    @Volatile private var activeWatch: CodeScopeWatch? = null

    private val refreshTimer = newTimer { if (fullLoadRequested) refresh(stopRuns = false) else scan() }
    private val activeRefreshTimer = newTimer { refreshActiveReview() }

    /** Whether the scope is being listed or read. */
    val isReading: Boolean get() = refreshJob?.isActive == true

    /** Whether the current scope is the one loaded into the active review, rather than only listed or still being read. */
    val isScopeLoaded: Boolean get() = scope?.let { snapshot?.scope?.sameFiles(it) } == true

    /** Whether the current scope is being read in full, rather than listed. */
    fun loadingFull(): Boolean = fullLoadRequested && isReading

    /**
     * Keep preview work out of the active review until the requested scope has loaded. Analyses to run load the scope now;
     * without them the review waits on its listing until a view needs the files.
     */
    fun startReview(pipelines: Set<ReviewPipeline>) {
        if (scope == null) return
        when {
            isScopeLoaded -> review.schedule(pipelines)
            pipelines.isEmpty() -> deferLoad()
            else -> {
                pendingScopePipelines.addAll(pipelines)
                if (!loadingFull()) refresh(stopRuns = true)
            }
        }
    }

    /**
     * Moves the review to the current scope without reading it: the hub opens on the listing, and the first view that needs
     * the files loads them, even if the Start page previews another scope by then. A review of another scope stops, as a load of
     * this one would stop it.
     */
    fun deferLoad() {
        if (disposed || loadingFull()) return
        val deferred = scope ?: return
        pauseActiveRefresh()
        if (snapshot != null && !review.refreshing) review.invalidate(stop = true)
        review.sourceLoader =
            ReviewSourceLoader(
                label = { deferredScopeLabel(deferred) },
                isLoading = ::loadingFull,
                start = {
                    if (!disposed && !loadingFull()) {
                        if (scope?.sameFiles(deferred) != true) showScope(deferred)
                        refresh(stopRuns = false)
                    }
                },
            )
    }

    private fun deferredScopeLabel(current: CodeScope): String {
        val listed = listing?.takeIf { it.scope.sameFiles(current) }?.paths?.size
        return "Scope: ${current.displayName}" + listed?.let { " · $it ${if (it == 1) "file" else "files"} listed" }.orEmpty()
    }

    /**
     * Applies [scope]. With [load] true (or when reloading the already loaded scope), reads file contents and updates the
     * review; otherwise performs a fast VFS-only listing without reading file contents or running analysis.
     */
    fun setScope(
        scope: CodeScope,
        load: Boolean = false,
    ) {
        if (disposed) return
        applyScope(scope)
        if (load || isScopeLoaded) refresh(stopRuns = true) else scan()
    }

    /**
     * Lists [scope] on the Start page and leaves the review and its runs alone. The scope the review holds shows its loaded files.
     * Not for use while the review is [loadingFull], as that would end its load.
     */
    fun preview(scope: CodeScope) {
        if (disposed) return
        applyScope(scope)
        if (isScopeLoaded && review.sourceLoader == null) refresh(stopRuns = false) else scan()
    }

    /** Opens the Code wall on [target] once the scope being read has loaded; another scope or a failed load drops it. */
    fun openWallAfterLoad(target: VirtualFile) {
        pendingWall = target
    }

    private fun applyScope(scope: CodeScope) {
        pendingWall = null
        if (this.scope?.sameFiles(scope) != true) {
            pendingScopePipelines.clear()
            review.dropViewAfterLoad()
        }
        showScope(scope)
    }

    private fun showScope(scope: CodeScope) {
        this.scope = scope
        selectedWatch =
            activeWatch?.takeIf { it.scope.sameFiles(scope) }
                ?: selectedWatch?.takeIf { it.scope.sameFiles(scope) }
                ?: CodeScopeWatch(scope)
        display.showScope(scope)
    }

    /**
     * Makes [loaded], read elsewhere, the review's source unless it already reviews the same files: its scope becomes the
     * current one, and later edits reload it like any scope.
     */
    fun adopt(loaded: CodeSnapshot) {
        if (review.shows(loaded)) return
        refreshTimer.stop()
        refreshJob?.cancel()
        refreshJob = null
        fullLoadRequested = true
        activeRefreshTimer.stop()
        activeRefreshJob?.cancel()
        applyScope(loaded.scope)
        review.invalidate(stop = true)
        // The new files were not asked to run what the Start page scheduled for the previous scope.
        review.dropScheduledPipelines()
        pendingScopePipelines.clear()
        review.initialize(loaded) {
            apply(loaded, buildCodeFileTree(loaded.files, loaded.baseFolder))
            display.showLoading(false)
            display.updateControls()
        }
    }

    /** The watched scopes that [events] concern, each to be passed to [scheduleRefresh] on the EDT. Callable from any thread. */
    fun affectedBy(events: List<VFileEvent>): List<CodeScopeWatch> {
        val selected = selectedWatch
        val active = activeWatch
        return listOfNotNull(selected, active.takeIf { it !== selected })
            .filter { watch -> events.any { watch.affectedBy(it, isInContent) } }
    }

    fun scheduleRefresh(watch: CodeScopeWatch) {
        if (disposed) return
        when {
            selectedWatch?.scope?.sameFiles(watch.scope) == true -> refreshTimer.restart()
            activeWatch?.scope?.sameFiles(watch.scope) == true -> activeRefreshTimer.restart()
        }
    }

    /** A save in the active review leaves the Start page's independent listing and selection intact. */
    private fun refreshActiveReview() {
        val previous = snapshot ?: return
        if (disposed) return
        // The review waits to load another scope; the snapshot it replaces need not follow edits.
        if (review.sourceLoader != null) return
        if (fullLoadRequested) {
            activeRefreshPending = true
            return
        }
        activeRefreshPending = false
        activeRefreshJob?.cancel()
        activeRefreshJob =
            coroutines.launch {
                runCatchingReported(LOG, "Could not reload ${previous.scope.displayName}") {
                    val loaded = reader.load(previous.scope, previous, showProgress = false)
                    coroutineContext.ensureActive()
                    updateReview(loaded)
                }
            }
    }

    /** Holds refresh work for the active snapshot in case a replacement load fails and restores it. */
    private fun pauseActiveRefresh() {
        activeRefreshPending = activeRefreshPending || activeRefreshTimer.isRunning || activeRefreshJob?.isActive == true
        activeRefreshTimer.stop()
        activeRefreshJob?.cancel()
    }

    /**
     * Lists the paths in [scope] in the background using only the VFS/index — no file contents are read,
     * parsed, or chunked, and no running review is interrupted.
     */
    private fun scan() {
        if (disposed) return
        // Switching to a preview must preserve an edit already debouncing or reloading on the Start page.
        if (fullLoadRequested) {
            snapshot?.let { previous ->
                if (activeRefreshPending || refreshTimer.isRunning || isReading) activeRefreshTimer.restart()
                if (review.refreshing) review.update(previous)
            }
        }
        fullLoadRequested = false
        pendingScopePipelines.clear()
        refreshTimer.stop()
        val scope = scope ?: return
        refreshJob?.cancel()
        display.showStatus("Listing ${scope.displayName}…", scope.absolutePath)
        display.showLoading(true)
        refreshJob =
            coroutines.launch(start = CoroutineStart.LAZY) {
                try {
                    runCatchingReported(LOG, "Could not list ${scope.displayName}") {
                        val listed = reader.list(scope, snapshot)
                        val files =
                            withContext(Dispatchers.Default) {
                                buildScopeListingTree(listed.paths, listed.baseFolder)
                            }
                        applyListing(listed, files)
                    }.onFailure {
                        display.showStatus("Could not list ${scope.displayName}: ${describeFailure(it)}")
                    }
                } catch (e: CancellationException) {
                    coroutineContext.ensureActive()
                    display.showStatus("Listing ${scope.displayName} cancelled. Click Refresh to retry.", toolTip = null)
                    throw e
                } finally {
                    if (refreshJob === coroutineContext[Job]) {
                        refreshJob = null
                        display.showLoading(false)
                        display.updateControls()
                    }
                }
            }
        refreshJob?.start()
        display.updateControls()
    }

    /** Shows the fast VFS [listed] files on the Start page without touching the active review. */
    private fun applyListing(
        listed: CodeScopeListing,
        files: DefaultMutableTreeNode,
    ) {
        listing = listed
        selectedWatch = CodeScopeWatch(listed.scope, listed.dependencyPaths)
        display.showListing(listed, files)
    }

    /**
     * Loads the scope in the background, reusing unchanged files of the current snapshot. [stopRuns] stops the review's replies
     * and runs (a new scope or an explicit refresh); a reload after edits leaves runs going, and the review applies it afterwards.
     */
    private fun refresh(stopRuns: Boolean) {
        if (disposed) return
        fullLoadRequested = true
        pauseActiveRefresh()
        refreshTimer.stop()
        val scope = scope ?: return
        refreshJob?.cancel()
        if (stopRuns) review.invalidate(stop = true)
        display.showStatus("Loading ${scope.displayName}…", scope.absolutePath)
        val previous = snapshot
        display.showLoading(true)
        var applied = false
        var failure: Throwable? = null
        val job =
            coroutines.launch(start = CoroutineStart.LAZY) {
                runCatchingReported(LOG, "Could not load ${scope.displayName}") {
                    val loaded = reader.load(scope, previous, showProgress = true)
                    review.preload(loaded)
                    val files =
                        withContext(Dispatchers.Default) {
                            buildCodeFileTree(loaded.files, loaded.baseFolder)
                        }
                    coroutineContext.ensureActive()
                    apply(loaded, files)
                    applied = true
                    review.schedule(pendingScopePipelines)
                    pendingScopePipelines.clear()
                    pendingWall?.let { target ->
                        pendingWall = null
                        review.openWall(loaded, target)
                    }
                    review.openViewAfterLoad()
                }.onFailure { failure = it }
            }
        refreshJob = job
        // The job can be cancelled before its coroutine body starts.
        job.invokeOnCompletion { cause ->
            coroutines.launch {
                if (disposed || refreshJob !== job) return@launch
                refreshJob = null
                if (!applied) {
                    fullLoadRequested = previous?.scope?.sameFiles(scope) == true
                    if (previous != null && review.refreshing) review.update(previous)
                    if (activeRefreshPending && !fullLoadRequested) activeRefreshTimer.restart()
                    pendingScopePipelines.clear()
                    pendingWall = null
                    review.dropViewAfterLoad()
                }
                val error = failure
                when {
                    error != null -> display.showStatus("Could not load ${scope.displayName}: ${describeFailure(error)}")
                    !applied && cause is CancellationException ->
                        display.showStatus("Loading ${scope.displayName} cancelled. Click Refresh to retry.")
                }
                display.showLoading(false)
                display.updateControls()
                review.sourceLoadChanged()
            }
        }
        job.start()
        display.updateControls()
        review.sourceLoadChanged()
    }

    /** Shows [loaded] and its [files] on the Start page and moves the review to it. */
    private fun apply(
        loaded: CodeSnapshot,
        files: DefaultMutableTreeNode,
    ) {
        activeRefreshPending = false
        listing = null
        val removed = updateReview(loaded)
        selectedWatch = activeWatch
        display.showLoaded(loaded, files, removed)
    }

    private fun updateReview(loaded: CodeSnapshot): Int {
        // A refresh can requeue the active run. It may resume only if we kept its scope.
        if (snapshot?.scope?.sameFiles(loaded.scope) == false) review.dropScheduledPipelines()
        snapshot = loaded
        val paths =
            if (loaded.scope.entry || loaded.scope.filePaths != null) loaded.files.mapTo(hashSetOf()) { it.absolutePath } else emptySet()
        activeWatch = CodeScopeWatch(loaded.scope, paths)
        return review.update(loaded)
    }

    /** Stops waiting for edits; the owner of [coroutines] cancels the reading itself. */
    fun dispose() {
        disposed = true
        refreshTimer.stop()
        activeRefreshTimer.stop()
    }
}
