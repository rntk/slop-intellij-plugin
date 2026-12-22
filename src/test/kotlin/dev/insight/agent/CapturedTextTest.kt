package dev.insight.agent

import dev.insight.codereview.CodeTextStore
import dev.insight.codereview.spill
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CapturedTextTest {
    private val directory = Files.createTempDirectory("captured-text-test")

    @After
    fun cleanUp() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `line starts and newline counts match the text for every range`() {
        for (text in listOf("", "\n", "\n\n", "a", "a\n", "a\nb", "\na\n\nbc\n", "a\n\n\nb")) {
            val captured = CapturedText.of(text)
            val starts = listOf(0) + text.indices.filter { text[it] == '\n' && it + 1 < text.length }.map { it + 1 }
            assertArrayEquals(starts.toIntArray(), captured.starts)
            for (first in text.indices) {
                for (last in first..text.lastIndex) {
                    val expected = text.substring(first, last + 1).count { it == '\n' }
                    assertEquals("$text $first..$last", expected, captured.newlines(first..last))
                }
            }
        }
    }

    @Test
    fun `long texts are spilled once and read back, short and unencodable ones stay on the heap`() {
        CodeTextStore(directory).use { store ->
            val pool = CapturedTextPool(store::spill)
            val text = "val a = 1 // αβγ\n".repeat(200)
            val captured = pool.share(text)
            assertTrue(captured.spilled)
            assertEquals(text, captured.text)
            assertSame(captured, pool.share(String(text.toCharArray())))
            assertFalse(pool.share("short").spilled)
            val broken = "\uD800" + text
            assertFalse(pool.share(broken).spilled)
            assertEquals(broken, pool.share(broken).text)
        }
    }

    @Test
    fun `a trace stays available while a request reads a spilled document back`() =
        runBlocking {
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool =
                CapturedTextPool { text, _ ->
                    {
                        reading.countDown()
                        release.await(20, TimeUnit.SECONDS)
                        text
                    }
                }
            val trace = FileTrace("Read", pool)
            trace.register(listOf(TraceFile("a.kt", project = "some line\n".repeat(200))))
            val shown = "a.kt (lines 1-1 of 200)\n1| some line"
            val request =
                async(Dispatchers.IO) {
                    trace.complete(CompletionRequest(listOf(LlmMessage.tool("read", shown)))) { Completion("Answer") }
                }
            try {
                assertTrue(reading.await(10, TimeUnit.SECONDS))
                assertTrue(
                    CompletableFuture
                        .supplyAsync { trace.snapshot() }
                        .get(5, TimeUnit.SECONDS)
                        .requests
                        .isEmpty(),
                )
            } finally {
                release.countDown()
            }
            request.await()
            val evidence =
                trace
                    .snapshot()
                    .requests
                    .single()
                    .evidence
            assertEquals(listOf(0..8), evidence.getValue(TraceKey("a.kt", "Project")))
        }

    @Test
    fun `a trace measures spilled reads like held ones`() =
        runBlocking {
            CodeTextStore(directory).use { store ->
                val lines = List(300) { "line number $it" }
                val trace = FileTrace("Read", CapturedTextPool(store::spill))
                trace.register(listOf(TraceFile("a.kt", project = lines.joinToString("\n"))))
                val shown = "a.kt (lines 2-3 of 300)\n  2| ${lines[1]}\n  3| ${lines[2]}"
                trace.complete(CompletionRequest(listOf(LlmMessage.tool("read", shown)))) { Completion("Answer") }
                val data = trace.snapshot()
                val document = data.documents.getValue(TraceKey("a.kt", "Project"))
                assertTrue(document.content.spilled)
                val ranges =
                    data.requests
                        .single()
                        .evidence
                        .getValue(document.key)
                assertEquals("2–3", traceLines(document, ranges))
                val total = lines.sumOf { it.length }
                assertTrue(traceCoverage(document, ranges).endsWith("(${lines[1].length + lines[2].length}/$total)"))
            }
        }
}
