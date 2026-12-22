package dev.insight.callgraph

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.PsiModificationTracker
import dev.insight.core.withTextProgress
import dev.insight.graph.CallDirection
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphResult
import dev.insight.graph.exploreCalls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CallGraphRequest(
    val direction: CallDirection = CallDirection.BOTH,
    val depth: Int = 2,
    val includeLibraries: Boolean = false,
    val maxNodes: Int = 150,
)

/** PSI changes in languages covered by the call graph extensions. */
internal fun callGraphCodeStamp(project: Project): Long {
    val supports = CallGraphLanguageSupport.EP_NAME.extensionList
    return PsiModificationTracker
        .getInstance(project)
        .forLanguages { language -> supports.any { it.supportsLanguage(language) } }
        .modificationCount
}

/**
 * Runs [build] until no code changed while it ran, and returns the result with the stamp it is consistent with. The
 * application graph reads declarations and resolves references in separate per-file read actions, so an edit between
 * them can mix revisions; such a result is discarded, and the build retried once [stamp] stays unchanged across a
 * [pause]. A build that takes longer than the gaps between edits could otherwise retry for as long as the user types,
 * so after [attempts] builds the last result is returned with the stamp from before it ran: it is stale, and callers
 * that compare stamps rebuild instead of reusing it. [build] and [pause] carry cancellation.
 */
internal suspend fun <T> buildAtStableStamp(
    stamp: () -> Long,
    pause: suspend () -> Unit,
    retrying: () -> Unit = {},
    attempts: Int = 3,
    build: suspend () -> T,
): Pair<Long, T> {
    require(attempts > 0)
    var built = 0
    while (true) {
        val before = stamp()
        val result = build()
        var last = stamp()
        if (last == before || ++built >= attempts) return before to result
        retrying()
        while (true) {
            pause()
            val now = stamp()
            if (now == last) break
            last = now
        }
    }
}

@Service(Service.Level.PROJECT)
class CallGraphService(
    private val project: Project,
    val scope: CoroutineScope,
) {
    private val log = logger<CallGraphService>()

    /** The last application graph and the [codeStamp] it was built at. */
    @Volatile private var latestProject: Pair<Long, CallGraphResult>? = null

    /** Incremental resolution snapshot from the last consistent application graph build. */
    @Volatile private var latestSnapshot: ProjectGraphSnapshot? = null

    /** Serializes application graph builds, so concurrent callers of [currentProject] share one build. */
    private val building = Mutex()

    /** Builds a fresh application graph, after any build already running. */
    suspend fun buildProject(): CallGraphResult = building.withLock { buildProjectLocked() }

    private suspend fun buildProjectLocked(): CallGraphResult =
        withBackgroundProgress(project, "Building application graph") {
            withContext(Dispatchers.Default) {
                val started = System.nanoTime()
                var stage = "Waiting for project indexes"
                log.info("Building application graph for ${project.name}")
                try {
                    withTextProgress(stage) { report ->
                        var builtSnapshot: ProjectGraphSnapshot? = null
                        val (stamp, result) =
                            buildAtStableStamp(::codeStamp, pause = { delay(SETTLE_MS) }, retrying = {
                                stage = "Code changed during the build; waiting for edits to settle"
                                report(stage)
                                log.info(stage)
                            }) {
                                ProjectGraphAnalyzer.buildInSteps(
                                    project,
                                    progress = {
                                        stage = it
                                        report(it)
                                        log.debug(it)
                                    },
                                    previous = latestSnapshot,
                                    onSnapshot = { builtSnapshot = it },
                                )
                            }
                        latestProject = stamp to result
                        if (codeStamp() == stamp) latestSnapshot = builtSnapshot
                        result
                    }.also {
                        log.info(
                            "Built application graph: ${it.graph.nodes.size} symbols, ${it.graph.edges.size} edges in ${(System.nanoTime() - started) / 1_000_000} ms",
                        )
                    }
                } catch (e: Exception) {
                    if (e is CancellationException || e is ControlFlowException) {
                        log.info("Application graph interrupted at: $stage")
                    } else {
                        log.warn("Application graph failed at: $stage", e)
                    }
                    throw e
                }
            }
        }

    /**
     * The last application graph while no code changed since it was built, otherwise a fresh one. Callers arriving during
     * a build wait for it and reuse its graph.
     */
    suspend fun currentProject(): CallGraphResult {
        fun reusable(stamp: Long) = latestProject?.takeIf { it.first == stamp }?.second
        reusable(codeStamp())?.let { return it }
        return building.withLock { reusable(codeStamp()) ?: buildProjectLocked() }
    }

    /** Pending [releaseProjectWhenUnused] check. */
    @Volatile private var releaseJob: Job? = null

    /**
     * Drops the cached application graph and its snapshot after [RELEASE_DELAY_MS] unless a side-by-side tab still shows a
     * graph by then. The graph covers every call site in the project, so it must not outlive its last consumer; the delay
     * keeps it for a quick reopen or a second "Side by side" on another symbol.
     */
    fun releaseProjectWhenUnused() {
        releaseJob?.cancel()
        releaseJob =
            scope.launch(Dispatchers.EDT) {
                delay(RELEASE_DELAY_MS)
                if (project.isDisposed || sideBySideTabOpen()) return@launch
                // A running build belongs to a caller that schedules its own release check when it finishes.
                if (!building.tryLock()) return@launch
                try {
                    latestProject = null
                    latestSnapshot = null
                } finally {
                    building.unlock()
                }
            }
    }

    private fun sideBySideTabOpen(): Boolean =
        FileEditorManager.getInstance(project).openFiles.any { it is SourceCallChainFile && it.content != null }

    /**
     * Changes to the PSI of languages the call graph reads (and to roots, file types and deleted directories, which count
     * for every language), so edits to Markdown, JSON or saved boards keep the graph. Any thread; needs no read action.
     */
    fun codeStamp(): Long = callGraphCodeStamp(project)

    private companion object {
        /** How long the code must stay unchanged before a build interrupted by edits starts again. */
        const val SETTLE_MS = 500L

        /** How long an unused application graph is kept before [releaseProjectWhenUnused] drops it. */
        const val RELEASE_DELAY_MS = 120_000L
    }

    /**
     * Explores the graph in the background. Each expansion runs in its own read action that waits
     * for indexing, so typing and indexing are not blocked for the whole search.
     */
    suspend fun build(
        root: SmartPsiElementPointer<PsiElement>,
        request: CallGraphRequest,
    ): CallGraphResult? =
        withBackgroundProgress(project, "Building call graph") {
            withContext(Dispatchers.Default) {
                val tracker = PsiModificationTracker.getInstance(project)
                val (stamp, result) =
                    buildAtStableStamp(tracker::getModificationCount, pause = { delay(SETTLE_MS) }) {
                        explore(root, request)
                    }
                if (result == null || result.graph.truncated || tracker.modificationCount == stamp) return@withContext result
                CallGraphResult(result.graph.copy(truncated = true), result.pointers, result.occurrences)
            }
        }

    private suspend fun explore(
        root: SmartPsiElementPointer<PsiElement>,
        request: CallGraphRequest,
    ): CallGraphResult? {
        val element = smartReadAction(project) { root.element?.takeIf { it.isValid } } ?: return null
        val exploration =
            exploreCalls(
                element,
                request.direction,
                request.depth,
                request.maxNodes,
                callers = { smartReadAction(project) { CallGraphAnalyzer.callers(it, request.maxNodes) } },
                callees = { smartReadAction(project) { CallGraphAnalyzer.callees(it, request.includeLibraries) } },
                expandable = { smartReadAction(project) { CallGraphAnalyzer.isInProject(project, it) } },
            )
        return smartReadAction(project) {
            val pointerManager = SmartPointerManager.getInstance(project)
            val nodes =
                exploration.items.mapIndexed { id, item ->
                    CallGraphAnalyzer.describe(project, item, id, exploration.levels[id])
                }
            val pointers =
                exploration.items.map { item ->
                    item.takeIf { it.isValid }?.let(pointerManager::createSmartPsiElementPointer)
                }
            CallGraphResult(CallGraph(nodes, exploration.edges, exploration.truncated || pointers.any { it == null }), pointers)
        }
    }
}
