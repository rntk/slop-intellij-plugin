package dev.insight.enrichment

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import dev.insight.graph.FlowRegionEvidence
import dev.insight.settings.configuredLlmClient
import dev.insight.storage.InsightPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/**
 * Provides LLM-backed subflow summarization and manages the persistent enrichment cache.
 */
@Service(Service.Level.PROJECT)
class EnrichmentService(
    private val project: Project,
    val scope: CoroutineScope,
) {
    val cachePath: Path = InsightPaths.enrichmentCacheFile(InsightPaths.systemDir(), project.locationHash)
    private val cache = FileEnrichmentCache(cachePath)
    private val reportLock = Mutex()

    /** Legacy report path kept so storage cleanup can delete any previously generated report files. */
    val reportPath: Path get() = InsightPaths.enrichmentReportFile(InsightPaths.systemDir(), project.locationHash)

    /** Clears the persistent enrichment cache from memory and disk. */
    suspend fun clearCache() = cache.clear()

    /** Deletes any legacy report file on disk. */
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

    private suspend fun loadedCache(): EnrichmentCache = cache.also { it.preload() }

    private suspend fun llm() = withContext(Dispatchers.IO) { configuredLlmClient() }
}
