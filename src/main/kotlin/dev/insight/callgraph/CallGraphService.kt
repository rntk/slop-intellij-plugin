package dev.insight.callgraph

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.PsiModificationTracker
import dev.insight.graph.CallDirection
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphResult
import dev.insight.graph.exploreCalls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    return PsiModificationTracker.getInstance(project)
        .forLanguages { language -> supports.any { it.supportsLanguage(language) } }
        .modificationCount
}

@Service(Service.Level.PROJECT)
class CallGraphService(private val project: Project, val scope: CoroutineScope) {
    private val log = logger<CallGraphService>()
    /** The last application graph and the [codeStamp] it was built at. */
    @Volatile private var latestProject: Pair<Long, CallGraphResult>? = null
    /** Serializes application graph builds, so concurrent callers of [currentProject] share one build. */
    private val building = Mutex()

    /** Builds a fresh application graph, after any build already running. */
    suspend fun buildProject(): CallGraphResult = building.withLock { buildProjectLocked() }

    private suspend fun buildProjectLocked(): CallGraphResult = withBackgroundProgress(project, "Building application graph") {
        withContext(Dispatchers.Default) {
            val started = System.nanoTime()
            var stage = "Waiting for project indexes"
            log.info("Building application graph for ${project.name}")
            try {
                reportRawProgress { reporter ->
                    reporter.text(stage)
                    // Taken before the first file is read: an edit during the build leaves the result stale, so the
                    // next currentProject() rebuilds instead of reusing a graph that mixes before and after.
                    val stamp = codeStamp()
                    ProjectGraphAnalyzer.buildInSteps(project, {
                        stage = it
                        reporter.text(it)
                        log.debug(it)
                    }).also { latestProject = stamp to it }
                }.also {
                    log.info("Built application graph: ${it.graph.nodes.size} symbols, ${it.graph.edges.size} edges in ${(System.nanoTime() - started) / 1_000_000} ms")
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

    /**
     * Changes to the PSI of languages the call graph reads (and to roots, file types and deleted directories, which count
     * for every language), so edits to Markdown, JSON or saved boards keep the graph. Any thread; needs no read action.
     */
    fun codeStamp(): Long = callGraphCodeStamp(project)

    /**
     * Explores the graph in the background. Each expansion runs in its own read action that waits
     * for indexing, so typing and indexing are not blocked for the whole search.
     */
    suspend fun build(root: SmartPsiElementPointer<PsiElement>, request: CallGraphRequest): CallGraphResult? =
        withBackgroundProgress(project, "Building call graph") {
            withContext(Dispatchers.Default) {
                val element = smartReadAction(project) { root.element?.takeIf { it.isValid } } ?: return@withContext null
                val exploration = exploreCalls(
                    element, request.direction, request.depth, request.maxNodes,
                    callers = { smartReadAction(project) { CallGraphAnalyzer.callers(it, request.maxNodes) } },
                    callees = { smartReadAction(project) { CallGraphAnalyzer.callees(it, request.includeLibraries) } },
                    expandable = { smartReadAction(project) { CallGraphAnalyzer.isInProject(project, it) } },
                )
                smartReadAction(project) {
                    val pointers = SmartPointerManager.getInstance(project)
                    val nodes = exploration.items.mapIndexed { id, item ->
                        CallGraphAnalyzer.describe(project, item, id, exploration.levels[id])
                    }
                    CallGraphResult(
                        CallGraph(nodes, exploration.edges, exploration.truncated),
                        exploration.items.map { item -> item.takeIf { it.isValid }?.let(pointers::createSmartPsiElementPointer) },
                    )
                }
            }
        }
}
