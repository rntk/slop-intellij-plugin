package dev.insight.codereview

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

/** The current project's cached Deep topics symbol classifications. */
internal class DeepTopicsStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val hash = context.projectHash ?: return emptyList()
        val dir = InsightPaths.deepTopicsDir(context.systemDir, hash)
        val stats = measurePath(dir) ?: return emptyList()
        return listOf(
            pathItem(
                id = "current:deep-topics",
                name = InsightBundle.message("storage.deep.topics.name"),
                scope = StorageScope.CURRENT_PROJECT,
                kind = StorageKind.CACHE,
                path = dir,
                stats = stats,
                description = InsightBundle.message("storage.deep.topics.description"),
                delete = StorageDelete { it.projectService<DeepTopicsIndex>().clear() },
            ),
        )
    }
}
