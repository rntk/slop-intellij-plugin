package dev.insight.storage

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import dev.insight.InsightBundle
import dev.insight.callgraph.ChartScene
import dev.insight.callgraph.ChartTourStore
import dev.insight.callgraph.SavedTour
import dev.insight.callgraph.StoryBeat
import dev.insight.prompts.PromptConstructorState
import dev.insight.prompts.PromptKind
import dev.insight.prompts.PromptLibrary
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewedMarkStore
import dev.insight.settings.PreferenceKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path

class StoragePlatformTest : FileEditorManagerTestCase() {

    fun `test manual cleanup from outside the project clears its loaded review cache`() = runWithEvents {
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

    fun `test prompt library cleanup forgets a custom location and deletes only listed default files`() = runWithEvents {
        val defaultRoot = PromptConstructorState.defaultLibraryPath(requireNotNull(project.basePath))
        val customRoot = FileUtil.createTempDirectory("custom-prompt-library", "test", true).toPath()
        val state = project.service<PromptConstructorState>().state
        val manager = IdeStoredDataManager(project)
        try {
            Files.createDirectory(customRoot.resolve(".git"))
            val source = Files.writeString(customRoot.resolve("Source.kt"), "source")
            PromptLibrary(customRoot).save(PromptKind.PROMPT, "review", "custom prompt")
            state.libraryPath = customRoot.toString()
            state.draft = "Keep this draft"
            val customLibrary = manager.scan().single { it.id == "current:prompt-library" }
            assertEquals(StorageKind.PREFERENCE, customLibrary.kind)
            assertEquals(InsightBundle.message("storage.action.reset"), customLibrary.deleteLabel)
            val customResult = manager.deleteItems(listOf(customLibrary))
            assertEquals(1, customResult.deletedCount)
            assertTrue(customResult.failures.isEmpty())
            assertEquals("", state.libraryPath.orEmpty())
            assertEquals("Keep this draft", state.draft)
            assertTrue(Files.isDirectory(customRoot.resolve(".git")))
            assertEquals("source", Files.readString(source))
            assertEquals(1, PromptLibrary(customRoot).list().size)

            // Changing the custom library path after scan returns a failure with the bundle message.
            state.libraryPath = customRoot.toString()
            val staleCustomLibrary = manager.scan().single { it.id == "current:prompt-library" }
            state.libraryPath = defaultRoot.toString()
            val staleResult = manager.deleteItems(listOf(staleCustomLibrary))
            assertEquals(0, staleResult.deletedCount)
            assertEquals(1, staleResult.failures.size)
            assertEquals(InsightBundle.message("storage.prompt.library.changed"), staleResult.failures.single().message)
            state.libraryPath = ""

            val library = PromptLibrary(defaultRoot)
            library.save(PromptKind.PROMPT, "remove", "default prompt")
            val unrelated = Files.writeString(defaultRoot.resolve("README.md"), "unrelated")
            val defaultLibrary = manager.scan().single { it.id == "current:prompt-library" }
            assertEquals(1, defaultLibrary.itemCount)
            library.save(PromptKind.APPENDIX, "new", "created after scan")
            val defaultResult = manager.deleteItems(listOf(defaultLibrary))
            assertEquals(1, defaultResult.deletedCount)
            assertTrue(defaultResult.failures.isEmpty())
            assertEquals("unrelated", Files.readString(unrelated))
            assertEquals(listOf("new.md"), library.list().map { it.filename })
        } finally {
            FileUtil.delete(customRoot.toFile())
            FileUtil.delete(defaultRoot.toFile())
        }
    }

    fun `test IdeStoredDataManager scans and cleans caches, workspace state, and preferences`() = runWithEvents {
        val reviewCache = ReviewDiskCache.forProject(project)
        reviewCache.preload("slot-1")
        reviewCache.results("slot-1", save = true) { entries ->
            entries.getValue(ReviewDiskCache.SUMMARIES)["k1"] = "summary text"
        }
        // Flush or write directly so the file exists on disk immediately.
        reviewCache.write("results", "slot-1", "slot-1", com.google.gson.JsonObject().apply { addProperty("ok", true) })

        val markStore = project.service<ReviewedMarkStore>()
        markStore.set("scope-1", listOf("src/A.kt"), true)

        val tourStore = project.service<ChartTourStore>()
        tourStore.put(SavedTour("DemoTour", "Demo Tour", emptyList(), listOf(StoryBeat("Step 1", ChartScene())), savedAt = 1234L))

        val promptState = project.service<PromptConstructorState>().state
        promptState.draft = "Review this change"

        val props = PropertiesComponent.getInstance(project)
        props.setValue(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS, "test/")

        val manager = IdeStoredDataManager(project)
        val scanned = manager.scan()

        val cacheItem = scanned.firstOrNull { it.id == "current:review-cache" }
        assertNotNull("Review cache should be detected", cacheItem)
        assertTrue(cacheItem!!.isCleanableCache)

        assertTrue(scanned.any { it.id == "current:reviewed-marks" })
        assertTrue(scanned.any { it.id == "current:chart-tour:DemoTour" })
        assertTrue(scanned.any { it.id == "current:prompt-constructor-state" })
        assertTrue(scanned.any { it.id == "current:pref:${PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS}" })
        assertTrue(scanned.any { it.id == "ide:chat-settings" })

        val targetsToDelete = scanned.filter {
            it.id in setOf(
                "current:review-cache",
                "current:reviewed-marks",
                "current:chart-tour:DemoTour",
                "current:prompt-constructor-state",
                "current:pref:${PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS}",
            )
        }
        val deleteResult = manager.deleteItems(targetsToDelete)
        assertEquals(5, deleteResult.deletedCount)
        assertTrue(deleteResult.failures.isEmpty())

        assertEquals(ReviewedMarkStore.Summary(0, 0), markStore.summary())
        assertTrue(tourStore.tours.isEmpty())
        assertEquals("", promptState.draft.orEmpty())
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

    fun `test legacy boards require explicit saved data deletion`() = runWithEvents {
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

    fun `test deleting project state without its project is reported as a failure`() = runWithEvents {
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

    fun `test a contributor registered through the extension point is scanned and deletes its own items`() = runWithEvents {
        var deleted = false
        val contributor = object : StorageContributor {
            override suspend fun scan(context: StorageContext) = listOf(StoredDataItem("test:ep", "EP item", StorageScope.IDE_WIDE,
                StorageKind.CACHE, 1L, 1, null, "memory", null, "d", "d", StorageDelete { deleted = true }))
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
        val job = scope.launch { try { action() } catch (e: Throwable) { failure = e } }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Storage test should finish", { job.isCompleted }, 15)
            failure?.let { throw it }
        } finally {
            scope.cancel()
        }
    }
}
