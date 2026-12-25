package dev.insight.storage

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project

/** A per-project store that an open project keeps loaded. */
internal enum class LiveStore { REVIEW_CACHE, DEEP_TOPICS, ENRICHMENT_CACHE, ENRICHMENT_REPORT }

/**
 * Clears one [LiveStore] of an open project through the objects that hold it, so deleting its files does not leave them
 * loaded. Each feature registers the cleaners of its stores (extension point `dev.insight.liveStoreCleaner`).
 */
internal interface LiveStoreCleaner {
    val store: LiveStore

    suspend fun clear(project: Project)

    companion object {
        val EP_NAME: ExtensionPointName<LiveStoreCleaner> = ExtensionPointName.create("dev.insight.liveStoreCleaner")

        /** Clears [store] of [project]; fails when no cleaner is registered, as nothing would have been removed. */
        suspend fun clear(
            store: LiveStore,
            project: Project,
        ) {
            checkNotNull(EP_NAME.extensionList.firstOrNull { it.store == store }) { "No live store cleaner is registered for $store" }
                .clear(project)
        }
    }
}
