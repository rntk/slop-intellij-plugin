package dev.insight.enrichment

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.insight.storage.LiveStore
import dev.insight.storage.LiveStoreCleaner

internal class EnrichmentCacheCleaner : LiveStoreCleaner {
    override val store = LiveStore.ENRICHMENT_CACHE

    override suspend fun clear(project: Project) {
        project.service<EnrichmentService>().clearCache()
    }
}

internal class EnrichmentReportCleaner : LiveStoreCleaner {
    override val store = LiveStore.ENRICHMENT_REPORT

    override suspend fun clear(project: Project) {
        project.service<EnrichmentService>().deleteReport()
    }
}
