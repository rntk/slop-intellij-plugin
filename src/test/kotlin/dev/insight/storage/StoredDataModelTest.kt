package dev.insight.storage

import dev.insight.InsightBundle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class StoredDataModelTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `formatByteSize formats units cleanly`() {
        assertEquals("0 B", formatByteSize(0))
        assertEquals("512 B", formatByteSize(512))
        assertEquals("1.0 KB", formatByteSize(1024))
        assertEquals("1.5 MB", formatByteSize(1024L * 1536L))
        assertEquals("2.0 GB", formatByteSize(2L * 1024L * 1024L * 1024L))
    }

    @Test
    fun `measurePath and deletePathTree handle files, directories, and parent pruning`() {
        val root = temp.root.toPath()
        val insightDir = root.resolve(".insight")
        val cacheDir = insightDir.resolve("review-cache")
        Files.createDirectories(cacheDir.resolve("sub"))
        Files.write(cacheDir.resolve("a.json"), ByteArray(100))
        Files.write(cacheDir.resolve("sub/b.json"), ByteArray(250))

        val stats = measurePath(cacheDir)
        assertNotNull(stats)
        assertEquals(350L, stats!!.bytes)
        assertEquals(2, stats.fileCount)
        assertNull(measurePath(root.resolve("does-not-exist")))

        deletePathTree(cacheDir, pruneEmptyParentDir = insightDir)
        assertFalse(Files.exists(cacheDir))
        assertFalse("Empty parent .insight directory should be pruned", Files.exists(insightDir))
    }

    @Test
    fun `storage path validation refuses linked ancestors before recursive deletion`() {
        val project = temp.newFolder("project").toPath()
        val shared = temp.newFolder("shared").toPath()
        val cache = Files.createDirectory(shared.resolve("review-cache"))
        val results = Files.writeString(cache.resolve("results.json"), "saved")
        val insight = Files.createSymbolicLink(project.resolve(".insight"), shared)

        assertThrows(IOException::class.java) {
            deletePathTree(validateStoragePath(project, insight.resolve("review-cache")))
        }
        assertEquals("saved", Files.readString(results))
        assertTrue(Files.isSymbolicLink(insight))
    }

    @Test
    fun `storage path validation confines cleanup to strict descendants`() {
        val project = temp.newFolder("project").toPath()
        val file = Files.createFile(project.resolve("data"))

        assertEquals(project.toRealPath().resolve("data"), validateStoragePath(project, file))
        assertThrows(IOException::class.java) { validateStoragePath(project, project) }
        assertThrows(IOException::class.java) { validateStoragePath(project, project.resolve("../other")) }
    }

    @Test
    fun `scanOtherProjectsDiskData classifies open and closed projects and excludes current project`() {
        val systemDir = temp.root.toPath()
        val currentHash = "current-proj"
        val closedHash = "closed-proj"
        val openHash = "open-proj"

        Files.createDirectories(systemDir.resolve("insight/$currentHash/review-cache"))
        Files.write(systemDir.resolve("insight/$currentHash/review-cache/x.json"), ByteArray(50))

        Files.createDirectories(systemDir.resolve("insight/$closedHash/review-cache"))
        Files.write(systemDir.resolve("insight/$closedHash/review-cache/y.json"), ByteArray(200))
        Files.createDirectories(systemDir.resolve("insight/$closedHash/deep-topics"))
        Files.write(systemDir.resolve("insight/$closedHash/deep-topics/dt.json"), ByteArray(50))
        Files.createDirectories(systemDir.resolve("insight/$closedHash/canvas-sessions"))
        Files.write(systemDir.resolve("insight/$closedHash/canvas-sessions/s1.json"), ByteArray(300))
        Files.createDirectories(systemDir.resolve("insight-enrichment"))
        Files.write(systemDir.resolve("insight-enrichment/$closedHash.json"), ByteArray(100))

        Files.createDirectories(systemDir.resolve("insight/$openHash/review-cache"))
        Files.write(systemDir.resolve("insight/$openHash/review-cache/z.json"), ByteArray(400))
        Files.createDirectories(systemDir.resolve("insight/$openHash/canvas-sessions"))
        Files.write(systemDir.resolve("insight/$openHash/canvas-sessions/s2.json"), ByteArray(150))

        val items = scanOtherProjectsDiskData(systemDir, currentHash, mapOf(openHash to "MyOpenProject"))
        assertEquals(4, items.size)

        val closedCache = items.single { it.id == "other-project-cache:$closedHash" }
        assertTrue(closedCache.isCleanableCache)
        assertEquals(350L, closedCache.sizeBytes)
        assertEquals(StorageKind.CACHE, closedCache.kind)

        val closedSessions = items.single { it.id == "other-project-sessions:$closedHash" }
        assertFalse(closedSessions.isCleanableCache)
        assertTrue(closedSessions.canDelete)
        assertEquals(300L, closedSessions.sizeBytes)
        assertEquals(StorageKind.SAVED_DATA, closedSessions.kind)

        val openCache = items.single { it.id == "other-project-cache:$openHash" }
        assertFalse("Caches of open projects should not be auto-cleaned by Clean caches", openCache.isCleanableCache)
        assertTrue(openCache.name.contains("MyOpenProject"))

        val openSessions = items.single { it.id == "other-project-sessions:$openHash" }
        assertFalse(openSessions.canDelete)
    }

    @Test
    fun `summarizeStorage aggregates bytes by kind without double counting`() {
        val p = Path.of("/tmp/fake")
        val delete = StorageDelete {}
        val items =
            listOf(
                StoredDataItem(
                    "1",
                    "Review cache",
                    StorageScope.CURRENT_PROJECT,
                    StorageKind.CACHE,
                    1000L,
                    2,
                    null,
                    "a",
                    p,
                    "d",
                    "d",
                    delete,
                ),
                StoredDataItem("2", "API log", StorageScope.IDE_WIDE, StorageKind.LOG, 500L, 1, null, "b", p, "d", "d", delete),
                StoredDataItem(
                    "3",
                    "Canvas session",
                    StorageScope.CURRENT_PROJECT,
                    StorageKind.SAVED_DATA,
                    250L,
                    3,
                    null,
                    "c",
                    p,
                    "d",
                    "d",
                    delete,
                ),
                StoredDataItem(
                    "4",
                    "Pref",
                    StorageScope.CURRENT_PROJECT,
                    StorageKind.PREFERENCE,
                    10L,
                    null,
                    null,
                    "d",
                    null,
                    "d",
                    "d",
                    delete,
                ),
            )
        val summary = summarizeStorage(items)
        assertEquals(1760L, summary.totalBytes)
        assertEquals(1000L, summary.cacheBytes)
        assertEquals(500L, summary.logBytes)
        assertEquals(250L, summary.savedBytes)
        assertEquals(1000L, summary.cleanableCacheBytes)
        assertEquals(1, summary.cleanableCacheCount)
        assertEquals(4, summary.itemCount)
    }

    @Test
    fun `policy is derived from kind and the owning project`() {
        val cache = StoragePolicy.of(StorageKind.CACHE, deletable = true)
        assertTrue(cache.canDelete && cache.bulkCleanable && !cache.strongConfirm && !cache.opensSettings)
        assertEquals("Clear cache", cache.deleteLabel)

        val saved = StoragePolicy.of(StorageKind.SAVED_DATA, deletable = true)
        assertTrue(saved.canDelete && saved.strongConfirm && !saved.bulkCleanable)
        assertEquals("Delete", saved.deleteLabel)
        assertTrue(StoragePolicy.of(StorageKind.USER_FILES, deletable = true).strongConfirm)

        val preference = StoragePolicy.of(StorageKind.PREFERENCE, deletable = true)
        assertTrue(preference.canDelete && !preference.strongConfirm && !preference.bulkCleanable)
        assertEquals("Reset", preference.deleteLabel)

        val settings = StoragePolicy.of(StorageKind.SETTINGS, deletable = true)
        assertTrue(settings.opensSettings && settings.strongConfirm && !settings.bulkCleanable)
        val log = StoragePolicy.of(StorageKind.LOG, deletable = true)
        assertTrue(log.opensSettings && !log.strongConfirm && !log.bulkCleanable)
        assertEquals("Clear log", log.deleteLabel)

        assertFalse(StoragePolicy.of(StorageKind.SETTINGS, deletable = false).canDelete)
        assertFalse(StoragePolicy.of(StorageKind.CACHE, deletable = false).bulkCleanable)

        val open = OtherProjectRef("h", "Open")
        val openCache = StoragePolicy.of(StorageKind.CACHE, deletable = true, open)
        assertTrue(openCache.canDelete && openCache.strongConfirm && !openCache.bulkCleanable)
        assertFalse(StoragePolicy.of(StorageKind.SAVED_DATA, deletable = true, open).canDelete)
        val closed = OtherProjectRef("h", null)
        assertTrue(StoragePolicy.of(StorageKind.CACHE, deletable = true, closed).bulkCleanable)
        assertTrue(StoragePolicy.of(StorageKind.SAVED_DATA, deletable = true, closed).canDelete)
    }

    @Test
    fun `InsightPaths parses project hashes from enrichment file names`() {
        val system = Path.of("/sys")
        assertEquals("abc", InsightPaths.enrichmentProjectHash(InsightPaths.enrichmentCacheFile(system, "abc").fileName.toString()))
        assertEquals("abc", InsightPaths.enrichmentProjectHash(InsightPaths.enrichmentReportFile(system, "abc").fileName.toString()))
        assertEquals("a-b", InsightPaths.enrichmentProjectHash("a-b.json"))
        assertNull(InsightPaths.enrichmentProjectHash("abc.txt"))
        assertNull(InsightPaths.enrichmentProjectHash(".json"))
        assertNull(InsightPaths.enrichmentProjectHash("-report.json"))
        assertEquals(system.resolve("insight/abc/review-cache"), InsightPaths.reviewCacheDir(system, "abc"))
        assertEquals(system.resolve("insight/abc/deep-topics"), InsightPaths.deepTopicsDir(system, "abc"))
        assertEquals(system.resolve("insight/abc/canvas-sessions"), InsightPaths.canvasSessionsDir(system, "abc"))
    }

    @Test
    fun `manager reports a failure instead of a deletion when the item's project is unavailable`() =
        runBlocking {
            val needsProject =
                StoredDataItem(
                    "p",
                    "Marks",
                    StorageScope.CURRENT_PROJECT,
                    StorageKind.SAVED_DATA,
                    null,
                    null,
                    null,
                    "workspace",
                    null,
                    "d",
                    "d",
                    StorageDelete { it.requireProject() },
                )
            var deletedFile = false
            val diskOnly =
                StoredDataItem(
                    "f",
                    "File",
                    StorageScope.IDE_WIDE,
                    StorageKind.LOG,
                    1L,
                    1,
                    null,
                    "f",
                    null,
                    "d",
                    "d",
                    StorageDelete { deletedFile = true },
                )
            val readOnly = needsProject.copy(id = "r", delete = null)
            val manager =
                IdeStoredDataManager(
                    project = null,
                    contributors = {
                        listOf(
                            object : StorageContributor {
                                override suspend fun scan(context: StorageContext) = listOf(needsProject, diskOnly, readOnly)
                            },
                        )
                    },
                    createContext = { StorageContext(it, temp.root.toPath(), emptyMap()) { null } },
                )

            val items = manager.scan()
            assertEquals(3, items.size)
            val result = manager.deleteItems(items)
            assertEquals(1, result.deletedCount)
            assertTrue(deletedFile)
            assertEquals(listOf("Marks"), result.failures.map { it.item.name })
            assertEquals(InsightBundle.message("storage.error.project.unavailable"), result.failures.single().message)
        }

    @Test
    fun `closed project caches are deleted from disk and the empty project directory is pruned`() =
        runBlocking {
            val systemDir = temp.root.toPath()
            val hash = "closed"
            Files.createDirectories(InsightPaths.reviewCacheDir(systemDir, hash))
            Files.write(InsightPaths.reviewCacheDir(systemDir, hash).resolve("a.json"), ByteArray(10))
            Files.createDirectories(InsightPaths.deepTopicsDir(systemDir, hash))
            Files.write(InsightPaths.deepTopicsDir(systemDir, hash).resolve("dt.json"), ByteArray(7))
            Files.createDirectories(InsightPaths.enrichmentRoot(systemDir))
            Files.write(InsightPaths.enrichmentReportFile(systemDir, hash), ByteArray(5))
            val item = scanOtherProjectsDiskData(systemDir, null, emptyMap()).single()
            assertEquals("other-project-cache:$hash", item.id)
            assertEquals(22L, item.sizeBytes)

            val manager = IdeStoredDataManager(null, { emptyList() }, { StorageContext(it, systemDir, emptyMap()) { null } })
            assertEquals(1, manager.cleanCaches(listOf(item)).deletedCount)
            assertFalse(Files.exists(InsightPaths.projectDir(systemDir, hash)))
            assertFalse(Files.exists(InsightPaths.enrichmentReportFile(systemDir, hash)))
        }
}
