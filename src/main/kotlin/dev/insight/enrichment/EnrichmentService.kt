package dev.insight.enrichment

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import dev.insight.storage.InsightPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/** Deletes the legacy enrichment cache and report files that earlier versions wrote for this project. */
@Service(Service.Level.PROJECT)
class EnrichmentService(
    private val project: Project,
) {
    val cachePath: Path get() = InsightPaths.enrichmentCacheFile(InsightPaths.systemDir(), project.locationHash)

    val reportPath: Path get() = InsightPaths.enrichmentReportFile(InsightPaths.systemDir(), project.locationHash)

    suspend fun clearCache() {
        withContext(Dispatchers.IO) { Files.deleteIfExists(cachePath) }
    }

    suspend fun deleteReport() {
        withContext(Dispatchers.IO) { Files.deleteIfExists(reportPath) }
    }
}
