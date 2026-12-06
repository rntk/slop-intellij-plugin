package dev.insight.enrichment

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.core.withPhaseProgress
import dev.insight.core.withTextProgress
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphResult
import dev.insight.graph.FlowRegionEvidence
import dev.insight.graph.SymbolKind
import dev.insight.knowledge.ide.ProjectPaths
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredLlmClient
import dev.insight.storage.InsightPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/** One enrichment of one graph build. Ids in [enrichment] refer to [graph]. */
class EnrichmentSnapshot(
    val graph: CallGraph,
    val input: EnrichmentInput,
    val enrichment: Enrichment,
    val report: Path,
)

/**
 * Enriches the application graph with model judgments and keeps the latest result. Matching cached judgments are reused.
 */
@Service(Service.Level.PROJECT)
class EnrichmentService(
    private val project: Project,
    val scope: CoroutineScope,
) {
    @Volatile var latest: EnrichmentSnapshot? = null
        private set
    val cachePath: Path = InsightPaths.enrichmentCacheFile(InsightPaths.systemDir(), project.locationHash)
    private val cache = FileEnrichmentCache(cachePath)
    private val reportLock = Mutex()

    /** Where [enrich] writes the readable [EnrichmentReport]; outside the project so nothing is added to version control. */
    val reportPath: Path get() = InsightPaths.enrichmentReportFile(InsightPaths.systemDir(), project.locationHash)

    /** Clears the persistent enrichment cache from memory and disk. */
    suspend fun clearCache() = cache.clear()

    /** Deletes the report file; the in-memory [latest] enrichment stays usable. */
    suspend fun deleteReport() {
        reportLock.withLock {
            withContext(Dispatchers.IO) { Files.deleteIfExists(reportPath) }
        }
    }

    /** Reuses the existing LLM endpoint and persistent cache. */
    suspend fun summarizeSubflows(
        candidates: List<FlowRegionEvidence>,
        facts: Map<Int, SymbolFacts>,
        known: Map<Int, FunctionSummary> = emptyMap(),
    ): SubflowSummaries =
        withContext(Dispatchers.Default) {
            SubflowSummarizer(llm()::complete, loadedCache()).summarize(candidates, facts, known)
        }

    /** Bottom-up summaries of [input]'s functions (see [FunctionSummarizer]); cached judgments are shared with [enrich]. */
    suspend fun summarizeFunctions(
        input: EnrichmentInput,
        calls: Map<Int, List<dev.insight.graph.CallGraphEdge>>,
        heuristics: Map<Int, Heuristics>,
        visibility: Map<Int, Double>,
        options: SummaryOptions,
        progress: EnrichmentProgress = EnrichmentProgress.NONE,
    ): SummaryResult =
        withContext(Dispatchers.Default) {
            FunctionSummarizer(llm()::complete, loadedCache(), options).summarize(input, calls, heuristics, visibility, progress)
        }

    /** Copies full physical source lines and groups and summarizes them off the EDT. */
    suspend fun generateCanvas(
        result: CallGraphResult,
        nodeIds: List<Int>? = null,
        flow: Flow? = null,
        progress: EnrichmentProgress = EnrichmentProgress.NONE,
    ): CanvasData =
        withContext(Dispatchers.Default) {
            val selected = nodeIds ?: flow?.nodes
            val sources =
                smartReadAction(project) {
                    val lineStarts = hashMapOf<com.intellij.psi.PsiFile, IntArray>()
                    result.graph.nodes
                        .filter { it.inProject && it.kind == SymbolKind.FUNCTION && (selected == null || it.id in selected) }
                        .mapNotNull { node ->
                            ProgressManager.checkCanceled()
                            val element =
                                result.pointers
                                    .getOrNull(node.id)
                                    ?.element
                                    ?.takeIf { it.isValid } ?: return@mapNotNull null
                            val file = element.containingFile ?: return@mapNotNull null
                            val virtual = file.virtualFile ?: return@mapNotNull null
                            val offset = element.textRange.startOffset
                            val starts =
                                lineStarts.getOrPut(file) {
                                    val positions = mutableListOf(0)
                                    file.text.forEachIndexed { index, char -> if (char == '\n') positions += index + 1 }
                                    positions.toIntArray()
                                }
                            val found = starts.binarySearch(offset)
                            val startLine = (if (found >= 0) found else -found - 2) + 1
                            val relative = ProjectPaths.relative(project, virtual.path)
                            val qualified = listOf(node.container, node.name).filter { it.isNotBlank() }.joinToString(".")
                            node.id to
                                CanvasSource(
                                    node.id,
                                    element.text,
                                    virtual.path,
                                    relative,
                                    qualified,
                                    startLine,
                                    "$relative::$qualified",
                                )
                        }.toMap()
                }
            val snapshot = latest?.takeIf { it.graph === result.graph }
            val roles =
                snapshot
                    ?.enrichment
                    ?.groupLabels
                    .orEmpty()
                    .mapValues { it.value.summary.orEmpty() }
            val graph = if (flow == null) result.graph else result.graph.copy(edges = flow.edges)
            val document = CanvasDocumentBuilder.build(graph, sources, selected, roles)
            if (document.lines.isEmpty()) return@withContext CanvasData(document, emptyList())
            CanvasPipeline(llm()::complete, loadedCache()).generate(document, progress)
        }

    suspend fun enrich(
        result: CallGraphResult,
        options: EnrichmentOptions = EnrichmentOptions(),
    ): EnrichmentSnapshot =
        withBackgroundProgress(project, "Enriching application graph") {
            val facts = extractFacts(result)
            val input = EnrichmentInput(project.name, result.graph, facts, result.occurrences)
            withContext(Dispatchers.Default) {
                val pipeline = EnrichmentPipeline(decisions()::evaluate, llm()::complete, loadedCache(), options)
                val enrichment =
                    withPhaseProgress("Enriching application graph", "") { onProgress ->
                        pipeline.run(input) { phase, done, total -> onProgress(phase, done, total) }
                    }
                val report = reportPath
                val json = EnrichmentReport.toJson(input, enrichment)
                val snapshot = EnrichmentSnapshot(result.graph, input, enrichment, report)
                reportLock.withLock {
                    withContext(Dispatchers.IO) {
                        Files.createDirectories(report.parent)
                        Files.writeString(report, json)
                        latest = snapshot
                    }
                }
                snapshot
            }
        }

    /** Splits discovered starts without requiring a full enrichment run. */
    suspend fun splitFlows(
        result: CallGraphResult,
        entries: List<dev.insight.entrypoints.EntryPoint>,
        progress: (String) -> Unit = {},
    ): dev.insight.enrichment.ApplicationFlowResult =
        withBackgroundProgress(project, "Splitting application flows") {
            withTextProgress("Reading source facts…") { report ->
                val facts = extractFacts(result)
                val roots = ProjectPaths.rootPathsSuspending(project)
                withContext(Dispatchers.Default) {
                    dev.insight.enrichment
                        .ApplicationFlowSplitter(llm()::complete, loadedCache())
                        .split(result.graph, entries, roots, facts, latest) { message ->
                            report(message)
                            progress(message)
                        }
                }
            }
        }

    private suspend fun extractFacts(result: CallGraphResult): Map<Int, SymbolFacts> =
        withContext(Dispatchers.Default) {
            smartReadAction(project) { SymbolFactsExtractor.extract(project, result) }
        }

    private suspend fun loadedCache(): EnrichmentCache = cache.also { it.preload() }

    private suspend fun decisions() = withContext(Dispatchers.IO) { ChatSettings.getInstance().createDecisionsClient() }

    private suspend fun llm() = withContext(Dispatchers.IO) { configuredLlmClient() }
}
