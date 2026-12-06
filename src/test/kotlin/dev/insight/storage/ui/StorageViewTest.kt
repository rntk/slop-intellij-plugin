package dev.insight.storage.ui

import dev.insight.InsightBundle
import dev.insight.storage.OtherProjectRef
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.summarizeStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class StorageViewTest {
    private val cache = item("cache", "Review cache", StorageKind.CACHE, 4096L, path = Path.of("/tmp/cache"))
    private val log = item("log", "LLM API traffic log", StorageKind.LOG, 2048L, scope = StorageScope.IDE_WIDE)
    private val session = item("session", "Canvas session · Main", StorageKind.SAVED_DATA, 1024L)
    private val pref = item("pref", "Preference · ignore", StorageKind.PREFERENCE, null)
    private val settings = item("settings", "Insight Chat settings", StorageKind.SETTINGS, 512L, scope = StorageScope.IDE_WIDE)
    private val readOnly = item("ro", "Read-only", StorageKind.CACHE, 10L, deletable = false)
    private val otherCache =
        item(
            "other",
            "Project cache · x",
            StorageKind.CACHE,
            8192L,
            scope = StorageScope.OTHER_PROJECT,
            other = OtherProjectRef("x", null),
        )
    private val all = listOf(cache, log, session, pref, settings, readOnly, otherCache)

    @Test fun `categories match scope and kind groups`() {
        assertEquals(all, filterItems(all, "", StorageFilterCategory.ALL))
        assertEquals(listOf(log, settings), filterItems(all, "", StorageFilterCategory.IDE_WIDE))
        assertEquals(listOf(otherCache), filterItems(all, "", StorageFilterCategory.OTHER_PROJECTS))
        assertEquals(listOf(cache, readOnly, otherCache), filterItems(all, "", StorageFilterCategory.CACHES))
        assertEquals(listOf(session), filterItems(all, "", StorageFilterCategory.SAVED_DATA))
        assertEquals(listOf(pref, settings), filterItems(all, "", StorageFilterCategory.SETTINGS))
    }

    @Test fun `text filter ignores case and matches name, location, description, scope and kind`() {
        assertEquals(listOf(log), filterItems(all, "  api TRAFFIC ", StorageFilterCategory.ALL))
        assertEquals(listOf(cache), filterItems(all, "/tmp/cache", StorageFilterCategory.ALL))
        assertEquals(listOf(log, settings), filterItems(all, StorageScope.IDE_WIDE.label.uppercase(), StorageFilterCategory.ALL))
        assertEquals(listOf(pref), filterItems(all, StorageKind.PREFERENCE.label, StorageFilterCategory.ALL))
        assertEquals(emptyList<StoredDataItem>(), filterItems(all, "api", StorageFilterCategory.CACHES))
    }

    @Test fun `items sort largest first with unmeasured last and ties by scope then name`() {
        val tieB = item("b", "B", StorageKind.CACHE, 10L, scope = StorageScope.IDE_WIDE)
        val tieA = item("a", "A", StorageKind.CACHE, 10L, scope = StorageScope.IDE_WIDE)
        val sorted = sortItems(listOf(pref, tieB, readOnly, otherCache, tieA))
        assertEquals(listOf(otherCache, readOnly, tieA, tieB, pref), sorted)
    }

    @Test fun `summary text lists only the non-empty groups`() {
        assertEquals("15.5 KB on disk · 7 items · Caches: 12.0 KB · Logs: 2.0 KB · Saved: 1.0 KB", summaryText(summarizeStorage(all)))
        assertEquals("0 B on disk · 1 items", summaryText(summarizeStorage(listOf(pref))))
    }

    @Test fun `empty selection resets the delete button and disables actions`() {
        val details = selectionDetails(emptyList())
        assertEquals(InsightBundle.message("storage.action.delete.selected"), details.deleteText)
        assertFalse(details.canDelete || details.canReveal || details.opensSettings)
        assertEquals("", details.details)
    }

    @Test fun `single and multiple selections describe their items`() {
        val one = selectionDetails(listOf(cache))
        assertEquals(cache.name, one.title)
        assertEquals(cache.deleteLabel, one.deleteText)
        assertTrue(one.canDelete && one.canReveal)
        assertFalse(one.opensSettings)
        assertTrue(selectionDetails(listOf(settings)).opensSettings)
        assertFalse(selectionDetails(listOf(readOnly)).canDelete)

        val many = selectionDetails(listOf(cache, readOnly, pref))
        assertEquals(InsightBundle.message("storage.selection.many.title", 3), many.title)
        assertEquals(InsightBundle.message("storage.action.delete.selected.count", 2), many.deleteText)
        assertTrue(many.canDelete)
        assertFalse(many.canReveal)
        assertTrue(many.details.contains("• Preference · ignore (—) — loc-pref"))
    }

    @Test fun `deleting a cache uses its label and a light confirmation`() {
        val plan = deletePlan(listOf(cache, readOnly))!!
        assertEquals(listOf(cache), plan.targets)
        assertEquals(cache.deleteLabel, plan.confirmation.actionText)
        assertFalse(plan.confirmation.strong)
        assertTrue(plan.confirmation.message.startsWith("${cache.deleteLabel} \"Review cache\" (4.0 KB)?"))
        assertNull(deletePlan(listOf(readOnly)))
        assertNull(deletePlan(emptyList()))
    }

    @Test fun `saved data and settings need a strong confirmation`() {
        val single = deletePlan(listOf(session))!!.confirmation
        assertTrue(single.strong)
        assertTrue(single.message.endsWith(InsightBundle.message("storage.confirm.strong.one")))

        val mixed = deletePlan(listOf(cache, settings))!!.confirmation
        assertTrue(mixed.strong)
        assertEquals(InsightBundle.message("storage.confirm.delete.many.title"), mixed.title)
        assertEquals(InsightBundle.message("storage.action.delete.selected.count", 2), mixed.actionText)
        assertTrue(mixed.message.endsWith(InsightBundle.message("storage.confirm.strong.many")))

        assertFalse(deletePlan(listOf(cache, log, pref))!!.confirmation.strong)
    }

    @Test fun `a cache of an open project needs a strong confirmation`() {
        val openCache = otherCache.copy(otherProject = OtherProjectRef("x", "Open"))
        assertTrue(deletePlan(listOf(openCache))!!.confirmation.strong)
    }

    @Test fun `confirmation previews at most six items`() {
        val many = (1..8).map { item("c$it", "Cache $it", StorageKind.CACHE, it.toLong()) }
        val message = deletePlan(many)!!.confirmation.message
        assertTrue(message.contains("• Cache 6"))
        assertFalse(message.contains("• Cache 7"))
        assertTrue(message.contains(InsightBundle.message("storage.confirm.more", 2)))
    }

    @Test fun `clean caches takes only bulk-cleanable deletable caches`() {
        val plan = cleanCachesPlan(all)!!
        assertEquals(listOf(cache, otherCache), plan.targets)
        assertFalse(plan.confirmation.strong)
        assertEquals(InsightBundle.message("storage.action.clean.caches"), plan.confirmation.actionText)
        assertNull(cleanCachesPlan(listOf(session, readOnly)))
    }

    @Test fun `selection after a rescan keeps the same items and never moves to another row`() {
        assertEquals(listOf(1), retainedSelection(setOf("log"), listOf(cache, log, pref)))
        // The selected item was deleted: nothing is selected, not the largest row.
        assertEquals(emptyList<Int>(), retainedSelection(setOf("session"), listOf(cache, log, pref)))
        assertEquals(listOf(0, 2), retainedSelection(setOf("cache", "pref"), listOf(cache, log, pref)))
    }

    @Test fun `empty table text follows the scan state`() {
        assertEquals(InsightBundle.message("storage.table.scanning"), emptyTableText(loaded = false, scanFailed = false, anyItems = false))
        assertEquals("", emptyTableText(loaded = false, scanFailed = true, anyItems = false))
        assertEquals(InsightBundle.message("storage.table.empty"), emptyTableText(loaded = true, scanFailed = false, anyItems = false))
        assertEquals(InsightBundle.message("storage.table.no.match"), emptyTableText(loaded = true, scanFailed = false, anyItems = true))
    }

    private fun item(
        id: String,
        name: String,
        kind: StorageKind,
        size: Long?,
        scope: StorageScope = StorageScope.CURRENT_PROJECT,
        deletable: Boolean = true,
        path: Path? = null,
        other: OtherProjectRef? = null,
    ) = StoredDataItem(
        id,
        name,
        scope,
        kind,
        size,
        1,
        null,
        path?.toString() ?: "loc-$id",
        path,
        "desc $id",
        "details $id",
        if (deletable) StorageDelete {} else null,
        other,
    )
}
