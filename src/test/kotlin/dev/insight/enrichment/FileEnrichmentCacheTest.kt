package dev.insight.enrichment

import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FileEnrichmentCacheTest {
    @get:Rule val folder = TemporaryFolder()

    private fun path(): Path = folder.root.toPath().resolve("nested/cache.json")

    @Test fun `round trips texts`() =
        runBlockingWithTimeout {
            val cache = FileEnrichmentCache(path())
            cache.putText("t", "{\"label\":\"unicode ✓\"}")
            cache.flush()
            val reloaded = FileEnrichmentCache(path())
            assertEquals("{\"label\":\"unicode ✓\"}", reloaded.text("t"))
            assertNull(reloaded.text("missing"))
        }

    @Test fun `ignores invalid or legacy entries while loading valid texts`() {
        Files.createDirectories(path().parent)
        Files.writeString(
            path(),
            """{"version":1,"nodes":{"a":{"entryPoint":0.5}},"texts":{"ok":"hello","bad":{"nested":true}}}""",
        )
        val cache = FileEnrichmentCache(path())
        assertEquals("hello", cache.text("ok"))
        assertNull(cache.text("bad"))
    }

    @Test fun `corrupt file starts empty and can be overwritten`() =
        runBlockingWithTimeout {
            Files.createDirectories(path().parent)
            Files.writeString(path(), "{ this is not json")
            val cache = FileEnrichmentCache(path())
            assertNull(cache.text("a"))
            cache.putText("a", "value")
            cache.flush()
            assertEquals("value", FileEnrichmentCache(path()).text("a"))
        }

    @Test fun `version mismatch starts empty`() {
        Files.createDirectories(path().parent)
        Files.writeString(path(), """{"version":${FileEnrichmentCache.VERSION + 1},"texts":{"t":"x"}}""")
        val cache = FileEnrichmentCache(path())
        assertNull(cache.text("t"))
    }

    @Test fun `flush without changes writes nothing and leaves no temp files`() =
        runBlockingWithTimeout {
            val cache = FileEnrichmentCache(path())
            cache.flush()
            assertEquals(false, Files.exists(path()))
            cache.putText("t", "x")
            cache.flush()
            assertNotNull(cache.text("t"))
            assertEquals(listOf("cache.json"), Files.list(path().parent).use { s -> s.map { it.fileName.toString() }.toList() })
        }

    @Test fun `clear removes loaded and unloaded entries from subsequent writes`() =
        runBlockingWithTimeout {
            for (preload in listOf(false, true)) {
                FileEnrichmentCache(path()).apply {
                    putText("old", "persisted")
                    flush()
                }
                val cache = FileEnrichmentCache(path())
                if (preload) {
                    cache.preload()
                    assertEquals("persisted", cache.text("old"))
                    cache.putText("pending", "unflushed")
                }

                cache.clear()

                cache.preload()
                assertNull(cache.text("old"))
                assertNull(cache.text("pending"))
                cache.flush()
                assertEquals(false, Files.exists(path()))
                cache.putText("new", "retained")
                cache.flush()
                val reloaded = FileEnrichmentCache(path())
                assertNull(reloaded.text("old"))
                assertNull(reloaded.text("pending"))
                assertEquals("retained", reloaded.text("new"))
            }
        }

    @Test fun `concurrent writers are all persisted`() =
        runBlockingWithTimeout {
            val cache = FileEnrichmentCache(path())
            val executor =
                Executors.newFixedThreadPool(8) { task ->
                    Thread(task, "cache-test-writer").apply { isDaemon = true }
                }
            try {
                val writers =
                    (0 until 8).map { t ->
                        Callable {
                            repeat(50) {
                                cache.putText("$t-$it", "v-$t-$it")
                                if (it % 10 == 0) runBlockingWithTimeout { cache.flush() }
                            }
                        }
                    }
                // Bound the whole batch and propagate failures from every writer.
                executor.invokeAll(writers, 10, TimeUnit.SECONDS).forEach { it.get() }
            } finally {
                executor.shutdownNow()
            }
            cache.flush()
            val reloaded = FileEnrichmentCache(path())
            assertEquals("v-7-49", reloaded.text("7-49"))
            assertEquals(400, (0 until 8).sumOf { t -> (0 until 50).count { reloaded.text("$t-$it") != null } })
        }
}
