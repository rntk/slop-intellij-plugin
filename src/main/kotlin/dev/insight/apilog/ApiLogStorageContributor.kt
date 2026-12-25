package dev.insight.apilog

import com.intellij.openapi.components.service
import dev.insight.InsightBundle
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.measurePath
import dev.insight.storage.pathItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The IDE-wide LLM and Decisions API traffic logs. */
internal class ApiLogStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val recording =
            InsightBundle.message(
                if (service<ApiTrafficRecording>().recordApiTraffic) "storage.apilog.recording.on" else "storage.apilog.recording.off",
            )
        return ApiLogKind.entries.mapNotNull { kind ->
            val file = ApiLogs.file(kind)
            val stats = measurePath(file) ?: return@mapNotNull null
            pathItem(
                id = "ide:apilog:${kind.name.lowercase()}",
                name =
                    InsightBundle.message(
                        when (kind) {
                            ApiLogKind.LLM -> "storage.apilog.llm.name"
                            ApiLogKind.DECISIONS -> "storage.apilog.decisions.name"
                        },
                    ),
                scope = StorageScope.IDE_WIDE,
                kind = StorageKind.LOG,
                path = file,
                stats = stats,
                description = InsightBundle.message("storage.apilog.description", recording),
                delete = StorageDelete { withContext(Dispatchers.IO) { ApiLogs.clear(kind) } },
            )
        }
    }
}
