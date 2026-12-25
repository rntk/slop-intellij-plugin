package dev.insight.storage

import com.google.gson.JsonObject
import dev.insight.review.ReviewDiskCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant

class InsightCachePruningTest {
    @get:Rule val temp = TemporaryFolder()

    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private val old = now.minus(Duration.ofDays(60))

    private fun file(
        path: Path,
        time: Instant,
    ): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "{}")
        Files.setLastModifiedTime(path, FileTime.from(time))
        return path
    }

    @Test
    fun `old caches of closed projects are removed while sessions and recent or open caches stay`() {
        val system = temp.root.toPath()
        val closedCache = file(system.resolve("insight/closed/review-cache/a.json"), old)
        val closedDeepTopics = file(system.resolve("insight/closed/deep-topics/dt.json"), old)
        val closedSession = file(system.resolve("insight/closed/canvas-sessions/s.json"), old)
        val goneCache = file(system.resolve("insight/gone/review-cache/a.json"), old)
        val recentCache = file(system.resolve("insight/recent/review-cache/a.json"), now.minus(Duration.ofDays(1)))
        val recentDeepTopics = file(system.resolve("insight/recent/deep-topics/dt.json"), now.minus(Duration.ofDays(1)))
        val openCache = file(system.resolve("insight/open/review-cache/a.json"), old)
        val openDeepTopics = file(system.resolve("insight/open/deep-topics/dt.json"), old)
        val closedEnrichment = file(system.resolve("insight-enrichment/closed.json"), old)
        val closedReport = file(system.resolve("insight-enrichment/closed-report.json"), old)
        val openEnrichment = file(system.resolve("insight-enrichment/open.json"), old)

        InsightCachePruning.pruneSystemCaches(system, setOf("open"), now = now)

        assertFalse(Files.exists(closedCache.parent))
        assertFalse(Files.exists(closedDeepTopics.parent))
        assertTrue(Files.exists(closedSession))
        assertFalse("an emptied project directory is removed", Files.exists(goneCache.parent.parent))
        assertTrue(Files.exists(recentCache))
        assertTrue(Files.exists(recentDeepTopics))
        assertTrue(Files.exists(openCache))
        assertTrue(Files.exists(openDeepTopics))
        assertFalse(Files.exists(closedEnrichment))
        assertFalse(Files.exists(closedReport))
        assertTrue(Files.exists(openEnrichment))
    }

    @Test
    fun `a missing system directory is ignored`() {
        InsightCachePruning.pruneSystemCaches(temp.root.toPath().resolve("missing"), emptySet(), now = now)
    }

    @Test
    fun `pruning a cache with legacy marks removes the emptied project directory and creates no files`() {
        val system = temp.root.toPath()
        val directory = system.resolve("insight/closed/review-cache")
        ReviewDiskCache(directory).write(
            "results",
            "scope",
            "scope",
            JsonObject().apply {
                add("reviewed", JsonObject().apply { addProperty("evidence", "true") })
                add("summaries", JsonObject().apply { addProperty("summary", "generated") })
            },
        )
        Files.walk(directory).use { paths ->
            paths.filter { Files.isRegularFile(it) }.forEach { Files.setLastModifiedTime(it, FileTime.from(old)) }
        }

        InsightCachePruning.pruneSystemCaches(system, emptySet(), now = now)

        assertFalse(Files.exists(system.resolve("insight/closed")))
        assertEquals(emptyList<Path>(), Files.walk(system).use { paths -> paths.filter { !Files.isDirectory(it) }.toList() })
    }
}
