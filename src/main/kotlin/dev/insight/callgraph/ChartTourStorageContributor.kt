package dev.insight.callgraph

import com.intellij.openapi.components.service
import dev.insight.InsightBundle
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.formatTimestamp

/** Saved Flow Chart tours in the project workspace state. */
internal class ChartTourStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val project = context.liveProject ?: return emptyList()
        val tours = context.onEdt { project.service<ChartTourStore>().tours }
        return tours.map { tour ->
            val savedAt = tour.savedAt.takeIf { it > 0L }
            StoredDataItem(
                id = "current:chart-tour:${tour.name}",
                name = InsightBundle.message("storage.tour.name", tour.name),
                scope = StorageScope.CURRENT_PROJECT,
                kind = StorageKind.SAVED_DATA,
                sizeBytes =
                    TourJson
                        .write(listOf(tour))
                        .toByteArray()
                        .size
                        .toLong(),
                itemCount = tour.beats.size,
                lastModifiedMillis = savedAt,
                location = InsightBundle.message("storage.location.workspace", ChartTourStore.STATE_NAME),
                diskPath = null,
                description = InsightBundle.message("storage.tour.description", tour.beats.size, tour.functions.size),
                details =
                    listOf(
                        InsightBundle.message("storage.tour.details.title", tour.title),
                        InsightBundle.message("storage.tour.details.saved", formatTimestamp(savedAt)),
                        InsightBundle.message("storage.details.workspace"),
                    ).joinToString("\n"),
                delete =
                    StorageDelete { context ->
                        val store = context.projectService<ChartTourStore>()
                        context.onEdt { store.delete(tour.name) }
                    },
            )
        }
    }
}
