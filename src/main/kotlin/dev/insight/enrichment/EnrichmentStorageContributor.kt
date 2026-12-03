package dev.insight.enrichment

import dev.insight.InsightBundle
import dev.insight.storage.InsightPaths
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.measurePath
import dev.insight.storage.pathItem

/** The current project's graph enrichment cache and report. */
internal class EnrichmentStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val hash = context.projectHash ?: return emptyList()
        val cache = InsightPaths.enrichmentCacheFile(context.systemDir, hash)
        val report = InsightPaths.enrichmentReportFile(context.systemDir, hash)
        return listOfNotNull(
            measurePath(cache)?.let { stats ->
                pathItem(
                    id = "current:enrichment-cache",
                    name = InsightBundle.message("storage.enrichment.cache.name"),
                    scope = StorageScope.CURRENT_PROJECT,
                    kind = StorageKind.CACHE,
                    path = cache,
                    stats = stats,
                    description = InsightBundle.message("storage.enrichment.cache.description"),
                    delete = StorageDelete { it.projectService<EnrichmentService>().clearCache() },
                )
            },
            measurePath(report)?.let { stats ->
                pathItem(
                    id = "current:enrichment-report",
                    name = InsightBundle.message("storage.enrichment.report.name"),
                    scope = StorageScope.CURRENT_PROJECT,
                    kind = StorageKind.CACHE,
                    path = report,
                    stats = stats,
                    description = InsightBundle.message("storage.enrichment.report.description"),
                    delete = StorageDelete { it.projectService<EnrichmentService>().deleteReport() },
                )
            },
        )
    }
}
