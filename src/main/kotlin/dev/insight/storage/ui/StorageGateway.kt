package dev.insight.storage.ui

import com.intellij.openapi.project.Project
import dev.insight.storage.IdeStoredDataManager
import dev.insight.storage.StorageDeleteResult
import dev.insight.storage.StoredDataItem

/** What the Storage & Data page reads and removes; tests pass a fake. Implementations switch to IO themselves. */
internal interface StorageGateway {
    suspend fun scan(): List<StoredDataItem>

    suspend fun delete(items: List<StoredDataItem>): StorageDeleteResult

    suspend fun cleanCaches(items: List<StoredDataItem>): StorageDeleteResult
}

/** The IDE's stored data for [project], through [IdeStoredDataManager]. */
internal class IdeStorageGateway(
    project: Project?,
) : StorageGateway {
    private val manager = IdeStoredDataManager(project)

    override suspend fun scan() = manager.scan()

    override suspend fun delete(items: List<StoredDataItem>) = manager.deleteItems(items)

    override suspend fun cleanCaches(items: List<StoredDataItem>) = manager.cleanCaches(items)
}

/** Asks the user to confirm a destructive operation; true to go ahead. */
internal fun interface StorageConfirm {
    fun confirm(
        confirmation: StorageConfirmation,
        parent: javax.swing.JComponent,
    ): Boolean
}
