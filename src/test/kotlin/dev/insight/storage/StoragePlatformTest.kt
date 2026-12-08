package dev.insight.storage

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import dev.insight.InsightBundle
import dev.insight.callgraph.ChartScene
import dev.insight.callgraph.ChartTourStore
import dev.insight.callgraph.SavedTour
import dev.insight.callgraph.StoryBeat
import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewedMarkStore
import dev.insight.review.Summary
import dev.insight.review.atoms.AtomSourceFile
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomSummaryCache
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.sourceAtoms
import dev.insight.settings.PreferenceKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path

@Suppress("ktlint:standard:function-naming")
class StoragePlatformTest : FileEditorManagerTestCase() {
    fun `test cleaning the review cache deletes saved Atoms results`() =
        runWithEvents {
            val liveDisk = ReviewDiskCache.forProject(project)
            val disk = ReviewDiskCache(liveDisk.directory)
            val file = CodeFile("A.kt", "/src/A.kt", "fun one() = 1")
            val files = listOf(file)
            val atom = sourceAtoms(listOf(AtomSourceFile(file.path, file.text, null))).single()
            val unit = AtomUnit.of(listOf(atom))
            val summary = Summary.plain("Returns one.")
            AtomSummaryCache(disk, "code").save(files, mapOf(file.path to AtomSummaries(listOf(unit), mapOf(unit.id to summary))))

            val atoms = AtomSummaryCache(liveDisk, "code")
            assertEquals(summary, atoms.restore(files).getValue(file.path).summary(unit.id))

            val manager = IdeStoredDataManager(project)
            val item = manager.scan().single { it.id == "current:review-cache" }
            val result = manager.cleanCaches(listOf(item))
            assertEquals(1, result.deletedCount)
            assertTrue(result.failures.isEmpty())
            assertTrue(atoms.restore(files).isEmpty())
            assertFalse(Files.exists(liveDisk.directory))
            assertTrue(AtomSummaryCache(ReviewDiskCache(liveDisk.directory), "code").restore(files).isEmpty())
        }

    fun `test manual cleanup from outside the project clears its loaded review cache`() =
        runWithEvents {
            val cache = ReviewDiskCache.forProject(project)
            val slot = "cross-project"
            cache.preload(slot)
            cache.results(slot, save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["key"] = "cached" }
            cache.write("snapshot", slot, slot, com.google.gson.JsonObject())

            val manager = IdeStoredDataManager(null)
            val item = manager.scan().single { it.id == "other-project-cache:${project.locationHash}" }
            // The project may have opened since the inventory was scanned.
            assertEquals(0, manager.cleanCaches(listOf(item.copy(otherProject = item.otherProject!!.copy(openName = null)))).deletedCount)
            val deleteResult = manager.deleteItems(listOf(item))
            assertEquals(1, deleteResult.deletedCount)
            assertTrue(deleteResult.failures.isEmpty())
            assertTrue(cache.results(slot) { it.getValue(ReviewDiskCache.SUMMARIES).isEmpty() } == true)
        }

    fun `test IdeStoredDataManager scans and cleans caches, workspace state, and preferences`() =
        runWithEvents {
            val reviewCache = ReviewDiskCache.forProject(project)
            reviewCache.preload("slot-1")
            reviewCache.results("slot-1", save = true) { entries ->
                entries.getValue(ReviewDiskCache.SUMMARIES)["k1"] = "summary text"
            }
            // Flush or write directly so the file exists on disk immediately.
            reviewCache.write(
                "results",
                "slot-1",
                "slot-1",
                com.google.gson
                    .JsonObject()
                    .apply { addProperty("ok", true) },
            )

            val markStore = project.service<ReviewedMarkStore>()
            markStore.set("scope-1", listOf("src/A.kt"), true)

            val tourStore = project.service<ChartTourStore>()
            tourStore.put(SavedTour("DemoTour", "Demo Tour", emptyList(), listOf(StoryBeat("Step 1", ChartScene())), savedAt = 1234L))

            val props = PropertiesComponent.getInstance(project)
            props.setValue(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS, "test/")

            val manager = IdeStoredDataManager(project)
            val scanned = manager.scan()

            val cacheItem = scanned.firstOrNull { it.id == "current:review-cache" }
            assertNotNull("Review cache should be detected", cacheItem)
            assertTrue(cacheItem!!.isCleanableCache)

            assertTrue(scanned.any { it.id == "current:reviewed-marks" })
            assertTrue(scanned.any { it.id == "current:chart-tour:DemoTour" })
            assertTrue(scanned.any { it.id == "current:pref:${PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS}" })
            assertTrue(scanned.any { it.id == "ide:chat-settings" })

            val targetsToDelete =
                scanned.filter {
                    it.id in
                        setOf(
                            "current:review-cache",
                            "current:reviewed-marks",
                            "current:chart-tour:DemoTour",
                            "current:pref:${PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS}",
                        )
                }
            val deleteResult = manager.deleteItems(targetsToDelete)
            assertEquals(4, deleteResult.deletedCount)
            assertTrue(deleteResult.failures.isEmpty())

            assertEquals(ReviewedMarkStore.Summary(0, 0), markStore.summary())
            assertTrue(tourStore.tours.isEmpty())
            assertFalse(props.isValueSet(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS))

            // Clearing ReviewDiskCache must keep already-loaded slots writable without throwing IllegalStateException.
            reviewCache.results("slot-1", save = true) { entries ->
                assertTrue(entries.getValue(ReviewDiskCache.SUMMARIES).isEmpty())
                entries.getValue(ReviewDiskCache.SUMMARIES)["k2"] = "after clear"
            }

            val rescanned = manager.scan()
            assertNull(rescanned.firstOrNull { it.id == "current:review-cache" })
            assertFalse(rescanned.any { it.id == "current:reviewed-marks" })
            assertFalse(rescanned.any { it.id == "current:chart-tour:DemoTour" })
        }

    fun `test legacy boards require explicit saved data deletion`() =
        runWithEvents {
            val boards = Files.createDirectories(Path.of(project.basePath!!, ".insight", "boards"))
            val history = Files.writeString(boards.resolve("board.json"), "saved board history")
            try {
                val manager = IdeStoredDataManager(project)
                val item = manager.scan().single { it.id == "legacy:boards" }

                assertEquals(StorageKind.SAVED_DATA, item.kind)
                assertTrue(item.requiresStrongConfirm)
                assertFalse(item.isCleanableCache)
                assertEquals(0, manager.cleanCaches(listOf(item)).deletedCount)
                assertEquals("saved board history", Files.readString(history))

                val deleteResult = manager.deleteItems(listOf(item))
                assertEquals(1, deleteResult.deletedCount)
                assertTrue(deleteResult.failures.isEmpty())
                assertFalse(Files.exists(boards))
            } finally {
                Files.deleteIfExists(history)
                Files.deleteIfExists(boards)
            }
        }

    fun `test deleting project state without its project is reported as a failure`() =
        runWithEvents {
            val markStore = project.service<ReviewedMarkStore>()
            markStore.set("scope-unavailable", listOf("src/B.kt"), true)
            try {
                val item = IdeStoredDataManager(project).scan().single { it.id == "current:reviewed-marks" }
                val result = IdeStoredDataManager(null).deleteItems(listOf(item))
                assertEquals(0, result.deletedCount)
                assertEquals(InsightBundle.message("storage.error.project.unavailable"), result.failures.single().message)
                assertEquals(1, markStore.summary().marks)
            } finally {
                markStore.clear()
            }
        }

    fun `test a contributor registered through the extension point is scanned and deletes its own items`() =
        runWithEvents {
            var deleted = false
            val contributor =
                object : StorageContributor {
                    override suspend fun scan(context: StorageContext) =
                        listOf(
                            StoredDataItem(
                                "test:ep",
                                "EP item",
                                StorageScope.IDE_WIDE,
                                StorageKind.CACHE,
                                1L,
                                1,
                                null,
                                "memory",
                                null,
                                "d",
                                "d",
                                StorageDelete { deleted = true },
                            ),
                        )
                }
            StorageContributor.EP_NAME.point.registerExtension(contributor, testRootDisposable)
            val manager = IdeStoredDataManager(project)
            val scanned = manager.scan()
            val item = scanned.single { it.id == "test:ep" }
            assertTrue(scanned.any { it.id == "ide:chat-settings" })
            assertEquals(1, manager.cleanCaches(listOf(item)).deletedCount)
            assertTrue(deleted)
        }

    private fun runWithEvents(action: suspend () -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        var failure: Throwable? = null
        val job =
            scope.launch {
                try {
                    action()
                } catch (e: Throwable) {
                    failure = e
                }
            }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Storage test should finish", { job.isCompleted }, 15)
            failure?.let { throw it }
        } finally {
            scope.cancel()
        }
    }
}
