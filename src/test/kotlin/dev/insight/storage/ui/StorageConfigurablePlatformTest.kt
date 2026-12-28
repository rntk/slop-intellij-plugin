package dev.insight.storage.ui

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ex.ConfigurableExtensionPointUtil
import com.intellij.openapi.options.ex.ConfigurableVisitor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.InsightBundle
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageDeleteResult
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import kotlinx.coroutines.CompletableDeferred

@Suppress("ktlint:standard:function-naming")
class StorageConfigurablePlatformTest : BasePlatformTestCase() {
    private class FakeGateway(
        var items: List<StoredDataItem>,
    ) : StorageGateway {
        var scans = 0
        var gate: CompletableDeferred<Unit>? = null
        val deleted = mutableListOf<String>()

        override suspend fun scan(): List<StoredDataItem> {
            scans++
            gate?.await()
            return items
        }

        override suspend fun delete(items: List<StoredDataItem>): StorageDeleteResult {
            deleted += items.map { it.id }
            this.items = this.items.filterNot { it in items }
            return StorageDeleteResult(items.size)
        }

        override suspend fun cleanCaches(items: List<StoredDataItem>) = delete(items)
    }

    private val big = item("big", 4096L)
    private val small = item("small", 1024L)

    fun `test the page is shown below the chat settings`() {
        val root = ConfigurableExtensionPointUtil.getConfigurableGroup(project, true)
        val chat = ConfigurableVisitor.findById(CHAT_SETTINGS_ID, listOf(root)) as Configurable.Composite
        val page = chat.configurables.single { (it as? SearchableConfigurable)?.id == "dev.insight.workbench.storage" }
        assertEquals("Storage & Data", page.displayName)
        // Manage Stored Data looks the page up by its class.
        assertSame(page, ConfigurableVisitor.findByType(StorageConfigurable::class.java, listOf(root)))
    }

    fun `test the configurable creates its page, scans, and deletes only after confirmation`() {
        val gateway = FakeGateway(listOf(small, big))
        val asked = mutableListOf<StorageConfirmation>()
        var answer = false
        val configurable =
            StorageConfigurable(
                project,
                { gateway },
                StorageConfirm { c, _ ->
                    asked += c
                    answer
                },
            )
        try {
            assertNotNull(configurable.createComponent())
            assertFalse(configurable.isModified)
            val panel = configurable.panel!!
            panel.refresh()
            waitFor("scan") { panel.table.rowCount == 2 }
            assertEquals(listOf("big", "small"), (0 until 2).map { panel.table.getValueAt(it, 0) })
            assertTrue("Nothing is selected after a scan", panel.selectedItems().isEmpty())
            assertFalse(panel.deleteSelectedButton.isEnabled)

            panel.table.setRowSelectionInterval(1, 1)
            panel.deleteSelectedButton.doClick()
            assertEquals(small.deleteLabel, asked.single().actionText)
            assertTrue(gateway.deleted.isEmpty())

            answer = true
            panel.deleteSelectedButton.doClick()
            waitFor("delete") { panel.table.rowCount == 1 }
            assertEquals(listOf("small"), gateway.deleted)
            assertTrue("Selection does not move to another row after delete", panel.selectedItems().isEmpty())
            assertEquals(InsightBundle.message("storage.action.delete.selected"), panel.deleteSelectedButton.text)
        } finally {
            configurable.disposeUIResources()
        }
        assertNull(configurable.panel)
    }

    fun `test a refresh requested while busy runs after the current scan`() {
        val gateway = FakeGateway(listOf(big)).apply { gate = CompletableDeferred() }
        val configurable = StorageConfigurable(project, { gateway }, StorageConfirm { _, _ -> false })
        try {
            configurable.createComponent()
            val panel = configurable.panel!!
            panel.refresh()
            waitFor("first scan started") { gateway.scans == 1 }
            panel.refresh()
            gateway.items = listOf(big, small)
            gateway.gate!!.complete(Unit)
            waitFor("queued rescan") { gateway.scans == 2 && panel.table.rowCount == 2 }
        } finally {
            configurable.disposeUIResources()
        }
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) = PlatformTestUtil.waitWithEventsDispatching("Storage page should finish $what", condition, 10)

    private fun item(
        id: String,
        size: Long,
    ) = StoredDataItem(
        id,
        id,
        StorageScope.CURRENT_PROJECT,
        StorageKind.CACHE,
        size,
        1,
        null,
        "loc-$id",
        null,
        "desc",
        "details",
        StorageDelete {},
    )
}
