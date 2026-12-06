package dev.insight.storage

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private val LOG = logger<IdeStoredDataManager>()

/**
 * Lists and deletes Insight Workbench's stored data for [project] and the IDE by asking every registered
 * [StorageContributor]. It knows no kind of data itself: each item carries its own delete.
 */
internal class IdeStoredDataManager(
    private val project: Project?,
    private val contributors: () -> List<StorageContributor> = { StorageContributor.EP_NAME.extensionList },
    private val createContext: (Project?) -> StorageContext = StorageContext::create,
) {
    /** All items; a contributor that fails is logged and skipped so the others still show. */
    suspend fun scan(): List<StoredDataItem> =
        withContext(Dispatchers.IO) {
            val context = createContext(project)
            contributors().flatMap { contributor ->
                try {
                    contributor.scan(context)
                } catch (e: Exception) {
                    rethrowCancellation(e)
                    LOG.warn("Could not scan stored data of ${contributor.javaClass.name}", e)
                    emptyList()
                }
            }
        }

    /**
     * Deletes the deletable [items]; each failure is reported with its message and is not counted as deleted. The batch
     * is not cancellable, so closing the Settings dialog mid-delete does not leave it half done.
     */
    suspend fun deleteItems(items: List<StoredDataItem>): StorageDeleteResult =
        withContext(NonCancellable + Dispatchers.IO) {
            val context = createContext(project)
            var deleted = 0
            val failures = mutableListOf<StorageDeleteFailure>()
            for (item in items) {
                val delete = item.delete?.takeIf { item.canDelete } ?: continue
                try {
                    delete.delete(context)
                    deleted++
                } catch (e: Exception) {
                    LOG.warn("Could not delete stored data item '${item.name}'", e)
                    failures += StorageDeleteFailure(item, e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
                }
            }
            StorageDeleteResult(deleted, failures)
        }

    /** Deletes the bulk-cleanable caches among [items], skipping those of a project that has opened since the scan. */
    suspend fun cleanCaches(items: List<StoredDataItem>): StorageDeleteResult {
        val context = createContext(project)
        return deleteItems(
            items.filter { item ->
                item.isCleanableCache && item.otherProject?.let { context.openProject(it.hash) } == null
            },
        )
    }

    private fun rethrowCancellation(e: Exception) {
        if (e is CancellationException || e is ProcessCanceledException) throw e
    }
}
