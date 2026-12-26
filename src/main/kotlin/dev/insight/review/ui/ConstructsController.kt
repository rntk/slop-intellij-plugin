package dev.insight.review.ui

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewState
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private val LOG = logger<ConstructsController>()

/**
 * Owns the Constructs page's scan for one review: one result per revision of [state], scanned again once the page is shown
 * on a newer one. Runs on a single thread, the EDT, to which [scope] must dispatch.
 */
internal class ConstructsController(
    private val scope: CoroutineScope,
    private val state: ReviewState<*>,
    private val isDiff: Boolean,
    private val isDisposed: () -> Boolean,
    /** Finds the constructs of the files, off the EDT; it may be cancelled from its progress. */
    private val scan: suspend (List<ReviewSource>) -> ConstructReport,
    /** Shows the card of a finished scan and refreshes its stats. */
    private val onScanned: (ConstructsCard?) -> Unit,
) {
    private var job: Job? = null
    private var analyzedRevision = -1
    private var runningRevision = -1
    private var result: ConstructResult? = null

    /** Scans the files in scope, unless their revision was scanned already or is being scanned. */
    fun analyze() {
        if (isDisposed() || state.refreshing) return
        val revision = state.revision
        if (revision == analyzedRevision || revision == runningRevision) return
        val files = state.snapshotFiles
        job?.cancel()
        runningRevision = revision
        result = ConstructResult.Loading
        job =
            scope.launch {
                val scanned =
                    try {
                        ConstructResult.Ready(scan(files))
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        ConstructResult.Failed("Construct scan cancelled.")
                    } catch (e: Throwable) {
                        if (e is ControlFlowException || e is VirtualMachineError) throw e
                        LOG.warn("Construct analysis failed", e)
                        ConstructResult.Failed(e.message ?: e.javaClass.simpleName)
                    }
                if (isDisposed()) return@launch
                if (runningRevision == revision) runningRevision = -1
                if (state.revision != revision) return@launch
                analyzedRevision = revision
                result = scanned
                onScanned(card())
            }
    }

    /** The page's content, or null while it is not shown; starts the scan of a revision that has none yet. */
    fun card(): ConstructsCard? {
        if (!state.isShown(CanvasTabKey.Constructs)) return null
        if (!state.refreshing && state.revision != analyzedRevision && state.revision != runningRevision) {
            analyze()
        }
        return ConstructsCard(
            files = state.snapshotFiles,
            result = result ?: ConstructResult.Loading,
            isDiff = isDiff,
            revision = state.revision,
        )
    }

    /** The totals of the current revision's scan; nothing before it finished. */
    fun stats(): List<ReviewTileStat> {
        if (analyzedRevision != state.revision) return emptyList()
        val ready = result as? ConstructResult.Ready ?: return emptyList()
        val total = ready.report.totalRanges
        val fileCount = ready.report.filesWithConstructs.size
        return listOf(countStat(total, "occurrence"), countStat(fileCount, "file"))
    }

    fun cancel() {
        job?.cancel()
    }
}
