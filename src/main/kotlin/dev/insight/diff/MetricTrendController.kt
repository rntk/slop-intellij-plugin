package dev.insight.diff

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import dev.insight.core.LatestRun
import dev.insight.core.ProjectPaths
import dev.insight.model.ReviewFile
import dev.insight.ui.notifyWorkbench
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

private val LOG = logger<MetricTrendController>()

/**
 * Loads a review's commit-range metric trend and opens the diffs of its commits. Call it on the UI thread; [scope] must run
 * there too, as [setTrend] and [render] are called from it. A newer [load] supersedes an older one, and nothing is published
 * after [dispose].
 */
internal class MetricTrendController(
    private val scope: CoroutineScope,
    /** Where progress reported by [loadTrend] is published. */
    private val ui: CoroutineContext,
    private val trend: () -> MetricTrendResult,
    private val setTrend: (MetricTrendResult) -> Unit,
    private val render: () -> Unit,
    private val resolveRepository: suspend () -> String?,
    private val loadTrend: suspend (
        repository: String,
        range: String,
        pathSpecs: List<String>,
        onProgress: suspend (done: Int, total: Int) -> Unit,
    ) -> MetricTrend,
    private val loadCommitDiff: suspend (ReviewDiffRequest) -> List<ReviewFile>,
    private val openDiff: (List<ReviewFile>) -> Unit,
    private val notifyFailure: (title: String, text: String) -> Unit,
    /** Called as a load starts; what it returns gives the path filters once the repository is known. */
    private val capturePathSpecs: () -> (repository: String) -> List<String> = { { emptyList() } },
) {
    private val runs = LatestRun()
    private var disposed = false

    fun load(range: String) {
        if (disposed) return
        val trimmed = range.trim()
        val run = runs.begin()
        val pathSpecs = capturePathSpecs()
        setTrend(MetricTrendResult.Loading(trimmed))
        render()
        run.launch(scope) {
            val result =
                try {
                    ensureActive()
                    val repo = resolveRepository() ?: throw VcsException("No Git repository found in this project.")
                    val loaded =
                        loadTrend(repo, trimmed, pathSpecs(repo)) { done, total ->
                            withContext(ui) {
                                if (run.isCurrent && trend() is MetricTrendResult.Loading) {
                                    setTrend(MetricTrendResult.Loading(trimmed, done, total))
                                    render()
                                }
                            }
                        }
                    MetricTrendResult.Ready(loaded)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is ControlFlowException || e is VirtualMachineError) throw e
                    LOG.warn("Metric trend analysis failed", e)
                    MetricTrendResult.Failed(trimmed, e.message ?: e.javaClass.simpleName)
                }
            if (run.isCurrent) {
                setTrend(result)
                render()
                run.finish()
            }
        }
    }

    /** Opens what [point]'s commit changed; the baseline point has no commit of the range to show. */
    fun openCommit(point: MetricTrendPoint) {
        if (point.isBaseline) return
        val repo = (trend() as? MetricTrendResult.Ready)?.trend?.repository ?: return
        scope.launch {
            try {
                val files = loadCommitDiff(ReviewDiffRequest(ReviewDiffMode.REVISIONS, repo, "${point.hash}^", point.hash))
                if (!disposed && files.isNotEmpty()) openDiff(files)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is ControlFlowException || e is VirtualMachineError) throw e
                LOG.debug("Could not open diff for trend commit ${point.shortHash}", e)
                if (!disposed) {
                    notifyFailure(
                        "Commit diff unavailable",
                        "Could not open diff for ${point.shortHash}: ${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun dispose() {
        disposed = true
        runs.abandon()
    }
}

/** A [MetricTrendController] over [project]'s Git history. */
internal fun projectMetricTrendController(
    project: Project,
    scope: CoroutineScope,
    trend: () -> MetricTrendResult,
    setTrend: (MetricTrendResult) -> Unit,
    render: () -> Unit,
    resolveRepository: suspend () -> String?,
    openDiff: (List<ReviewFile>) -> Unit,
    capturePathSpecs: () -> (repository: String) -> List<String> = { { emptyList() } },
) = MetricTrendController(
    scope = scope,
    ui = Dispatchers.EDT,
    trend = trend,
    setTrend = setTrend,
    render = render,
    resolveRepository = resolveRepository,
    loadTrend = { repository, range, pathSpecs, onProgress ->
        loadMetricTrend(project, repository, range, DEFAULT_MAX_TREND_COMMITS, pathSpecs, onProgress)
    },
    loadCommitDiff = { request -> withContext(Dispatchers.IO) { DiffReviewLoader(project).load(emptySet(), request) }.files },
    openDiff = openDiff,
    notifyFailure = { title, text -> notifyWorkbench(project, title, text, NotificationType.WARNING) },
    capturePathSpecs = capturePathSpecs,
)

/** The repository holding [preferredFile], else one of the project's; [preferredFile] is read after the repositories are listed. */
internal suspend fun findTrendRepository(
    project: Project,
    preferredFile: () -> String?,
): String? {
    val repositories =
        withContext(Dispatchers.IO) {
            ReviewDiffProvider.EP_NAME.extensionList
                .flatMap { it.repositories(project) }
                .distinctBy { it.path }
        }
    val file = preferredFile()
    val roots = ProjectPaths.rootPathsSuspending(project)
    return preferredReviewRepository(repositories, file, roots)
}

internal fun selectedEditorPath(project: Project): String? =
    FileEditorManager
        .getInstance(project)
        .selectedFiles
        .firstOrNull()
        ?.path
