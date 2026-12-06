package dev.insight.storage

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import dev.insight.InsightBundle
import dev.insight.apilog.ApiLogKind
import dev.insight.apilog.ApiLogs
import dev.insight.codereview.DeepTopicsIndex
import dev.insight.codereview.extractDeepTopicUnitsFromOutline
import dev.insight.enrichment.EnrichmentService
import dev.insight.knowledge.KnowledgeService
import dev.insight.settings.ChatSettings
import dev.insight.settings.PreferenceKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path

/** Delete paths of the feature contributors, run through [IdeStoredDataManager] like the Storage page does. */
@Suppress("ktlint:standard:function-naming")
class StorageContributorDeletePlatformTest : FileEditorManagerTestCase() {
    private val root: Path get() = Path.of(project.basePath!!)

    fun `test knowledge base is deleted inside the project and read-only outside it`() =
        runWithEvents {
            val knowledge = Files.createDirectories(InsightPaths.projectLocalDir(root).resolve(InsightPaths.KNOWLEDGE))
            Files.writeString(knowledge.resolve("ledger.jsonl"), "{}")
            val manager = IdeStoredDataManager(project)
            val item = manager.scan().single { it.id == "current:knowledge-base" }
            assertTrue(item.canDelete)
            assertEquals(1, manager.deleteItems(listOf(item)).deletedCount)
            assertFalse(Files.exists(knowledge))
            assertFalse(Files.exists(InsightPaths.projectLocalDir(root)))

            val outside = Files.createTempDirectory("knowledge-outside")
            try {
                Files.writeString(outside.resolve("ledger.jsonl"), "{}")
                project.service<KnowledgeService>().useDirectory(outside)
                assertFalse(manager.scan().single { it.id == "current:knowledge-base" }.canDelete)
            } finally {
                project.service<KnowledgeService>().useDirectory(null)
                outside.toFile().deleteRecursively()
            }
        }

    fun `test an unopened API log is deleted`() =
        runWithEvents {
            val file = ApiLogs.directory.resolve(ApiLogKind.DECISIONS.fileName)
            Files.createDirectories(file.parent)
            Files.writeString(file, "{}\n")
            val manager = IdeStoredDataManager(project)
            val result = manager.deleteItems(listOf(manager.scan().single { it.id == "ide:apilog:decisions" }))
            assertEquals(1, result.deletedCount)
            assertTrue(result.failures.isEmpty())
            assertTrue(Files.notExists(file) || Files.size(file) == 0L)
        }

    fun `test enrichment cache and report are deleted`() =
        runWithEvents {
            val service = project.service<EnrichmentService>()
            Files.createDirectories(service.cachePath.parent)
            Files.writeString(service.cachePath, "{}")
            Files.writeString(service.reportPath, "report")
            val manager = IdeStoredDataManager(project)
            val items = manager.scan().filter { it.id == "current:enrichment-cache" || it.id == "current:enrichment-report" }
            assertEquals(2, items.size)
            val result = manager.cleanCaches(items)
            assertEquals(2, result.deletedCount)
            assertTrue(result.failures.isEmpty())
            assertFalse(Files.exists(service.cachePath))
            assertFalse(Files.exists(service.reportPath))
        }

    fun `test deep topics cache is scanned, cleaned, pruned on remove, and cleared across projects`() =
        runWithEvents {
            val index = project.service<DeepTopicsIndex>()
            val unit =
                extractDeepTopicUnitsFromOutline(
                    filePath = "src/Auth.kt",
                    absolutePath = "/project/src/Auth.kt",
                    text = "fun login() {}",
                    outline = null,
                ).single()
            val dir = InsightPaths.deepTopicsDir(InsightPaths.systemDir(), project.locationHash)
            var cleared = 0
            val unsubscribe = index.addClearListener { cleared++ }
            try {
                index.core.put(unit, "Auth > Login", "Signs in")
                index.flush()
                assertTrue(Files.exists(dir))

                val manager = IdeStoredDataManager(project)
                val item = manager.scan().single { it.id == "current:deep-topics" }
                assertEquals(StorageKind.CACHE, item.kind)
                assertTrue(item.isCleanableCache)

                val cleanResult = manager.cleanCaches(listOf(item))
                assertEquals(1, cleanResult.deletedCount)
                assertTrue(cleanResult.failures.isEmpty())
                assertEquals(1, cleared)
                assertNull(index.core.entries(unit.absolutePath))
                assertFalse(Files.exists(dir))
                assertFalse(manager.scan().any { it.id == "current:deep-topics" })

                // Removing all entries for a file and flushing deletes the on-disk file and prunes the empty directory.
                index.core.put(unit, "Auth > Login", "Signs in")
                index.flush()
                assertTrue(Files.exists(dir))
                index.core.remove(listOf(unit))
                index.flush()
                assertNull(index.core.entries(unit.absolutePath))
                assertFalse(Files.exists(dir))

                // Cross-project cleanup clears the live open project's DeepTopicsIndex in memory and on disk.
                index.core.put(unit, "Auth > Login", "Signs in")
                index.flush()
                val otherItem = IdeStoredDataManager(null).scan().single { it.id == "other-project-cache:${project.locationHash}" }
                val otherResult = IdeStoredDataManager(null).deleteItems(listOf(otherItem))
                assertEquals(1, otherResult.deletedCount)
                assertTrue(otherResult.failures.isEmpty())
                assertEquals(2, cleared)
                assertNull(index.core.entries(unit.absolutePath))
                assertFalse(Files.exists(dir))
            } finally {
                unsubscribe()
                index.clear()
            }
        }

    fun `test renaming a source directory drops deep topics for its files`() =
        runWithEvents {
            val directory = Files.createTempDirectory("deep-topics-source")
            val source = Files.writeString(directory.resolve("Auth.kt"), "fun login() {}")
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source)!!
            val parent = file.parent
            val index = project.service<DeepTopicsIndex>()
            val unit = extractDeepTopicUnitsFromOutline(file.name, file.path, "fun login() {}", outline = null).single()
            try {
                withContext(Dispatchers.IO) {
                    index.core.put(unit, "Auth > Login", null)
                    index.flush()
                }
                WriteAction.run<Throwable> { parent.rename(this, "${parent.name}-renamed") }
                withContext(Dispatchers.IO) {
                    withTimeout(5_000) {
                        while (index.core.entries(unit.absolutePath) != null) delay(10)
                    }
                    index.flush()
                    assertNull(index.core.entries(file.path))
                }
            } finally {
                WriteAction.run<Throwable> { parent.delete(this) }
                index.clear()
            }
        }

    fun `test legacy review caches, canvas sessions and boards are deleted and the local directory pruned`() =
        runWithEvents {
            val dirs =
                listOf(
                    InsightPaths.legacyReviewCacheDir(root),
                    InsightPaths.legacyDotReviewCacheDir(root),
                    InsightPaths.legacyCanvasSessionsDir(root),
                    InsightPaths.legacyBoardsDir(root),
                )
            dirs.forEach { Files.writeString(Files.createDirectories(it).resolve("data.json"), "{}") }
            val ids = setOf("legacy:review-cache", "legacy:dot-review-cache", "legacy:canvas-sessions", "legacy:boards")
            val manager = IdeStoredDataManager(project)
            val items = manager.scan().filter { it.id in ids }
            assertEquals(ids, items.map { it.id }.toSet())
            val result = manager.deleteItems(items)
            assertEquals(4, result.deletedCount)
            assertTrue(result.failures.isEmpty())
            dirs.forEach { assertFalse("$it should be gone", Files.exists(it)) }
            assertFalse(Files.exists(InsightPaths.projectLocalDir(root)))
        }

    fun `test removing chat models succeeds until the last model is left`() =
        runWithEvents {
            val state = ChatSettings.getInstance().state
            val saved = Triple(state.modelList.toList(), state.modelsMigrated, state.defaultModelId)
            try {
                state.modelList = mutableListOf(model("storage-a"), model("storage-b"), model(""))
                state.modelsMigrated = true
                state.defaultModelId = "storage-a"
                val manager = IdeStoredDataManager(project)
                val models = manager.scan().filter { it.id.startsWith("ide:model:") }
                assertEquals(3, models.size)
                assertFalse("A model without an id is not removable", models.single { it.id.startsWith("ide:model::") }.canDelete)

                assertEquals(1, manager.deleteItems(listOf(models.single { it.id.startsWith("ide:model:storage-a:") })).deletedCount)
                // Removing the same model again finds it already gone, which is not a failure.
                assertEquals(1, manager.deleteItems(listOf(models.single { it.id.startsWith("ide:model:storage-a:") })).deletedCount)
                assertEquals(1, manager.deleteItems(listOf(models.single { it.id.startsWith("ide:model:storage-b:") })).deletedCount)
                assertEquals(listOf(""), state.modelList.map { it.id.orEmpty() })

                state.modelList = mutableListOf(model("storage-c"))
                val failed = manager.deleteItems(listOf(manager.scan().single { it.id.startsWith("ide:model:storage-c:") }))
                assertEquals(0, failed.deletedCount)
                assertEquals(InsightBundle.message("storage.chat.model.last"), failed.failures.single().message)
            } finally {
                state.modelList = saved.first.toMutableList()
                state.modelsMigrated = saved.second
                state.defaultModelId = saved.third
            }
        }

    fun `test an IDE-wide preference is reset`() =
        runWithEvents {
            val key = PreferenceKeys.allApplicationPreferences().first().key
            val props = PropertiesComponent.getInstance()
            props.setValue(key, "changed")
            try {
                val manager = IdeStoredDataManager(project)
                val item = manager.scan().single { it.id == "ide:pref:$key" }
                assertEquals(StorageKind.PREFERENCE, item.kind)
                assertEquals(1, manager.deleteItems(listOf(item)).deletedCount)
                assertFalse(props.isValueSet(key))
            } finally {
                props.unsetValue(key)
            }
        }

    private fun model(id: String) =
        ChatSettings.ModelState().also {
            it.id = id
            it.name = id.ifEmpty { "unnamed" }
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
