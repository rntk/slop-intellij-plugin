package dev.insight.canvas

import dev.insight.callgraph.GapSource
import dev.insight.callgraph.GapUnit
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasGapRunsTest {
    private val model = CanvasSessionModel(CanvasSession.new("src/A.kt"))
    private var source: CanvasSource? = gapSource()
    private val statuses = mutableListOf<String>()
    private var finishes = 0
    private val summaries get() = model.card(CANVAS_ROOT)!!.gapSummaries.map { it.text }

    @Test
    fun `a run saves each summary, reports its progress and is then done`() =
        runBlockingWithTimeout {
            val progress = mutableListOf<Pair<Int, Int>>()
            val runs = runs(this, progress) { { _, unit -> "Line ${unit.first}" } }

            runs.start(CANVAS_ROOT)

            assertEquals(listOf("Line 0", "Line 1"), summaries)
            assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), progress)
            assertEquals(listOf("Summarizing gaps of A.kt: 1 / 2…", "Summarizing gaps of A.kt: 2 / 2…", ""), statuses)
            assertFalse(runs.running(CANVAS_ROOT))
            assertEquals(1, finishes)

            runs.start(CANVAS_ROOT)
            assertEquals("Every gap of this source is summarized.", statuses.last())
            assertEquals(1, finishes)
        }

    @Test
    fun `a card has one run at a time, which can be cancelled and started again`() =
        runBlockingWithTimeout {
            val replies = mutableListOf<CompletableDeferred<String>>()
            val runs = runs(this) { { _, _ -> CompletableDeferred<String>().also { replies += it }.await() } }

            runs.start(CANVAS_ROOT)
            runs.start(CANVAS_ROOT)
            assertEquals(1, replies.size)
            assertTrue(runs.running(CANVAS_ROOT))

            runs.cancelAll()
            assertFalse(runs.running(CANVAS_ROOT))
            assertEquals("A cancelled run clears its status", "", statuses.last())
            runs.start(CANVAS_ROOT)
            assertTrue("The cancelled run leaves the new one alone", runs.running(CANVAS_ROOT))
            runs.cancel(CANVAS_ROOT)
            assertFalse(runs.running(CANVAS_ROOT))
            assertEquals(2, finishes)
            assertEquals(emptyList<String>(), summaries)
        }

    @Test
    fun `a replaced source ends the run without its late summary`() =
        runBlockingWithTimeout {
            val reply = CompletableDeferred<String>()
            val runs = runs(this) { { _, _ -> reply.await() } }
            runs.start(CANVAS_ROOT)

            source = gapSource()
            reply.complete("Late")

            assertFalse(runs.running(CANVAS_ROOT))
            assertEquals(emptyList<String>(), summaries)
        }

    @Test
    fun `gaps that fail and a model that is unavailable are reported`() =
        runBlockingWithTimeout {
            runs(this) { { _, unit -> if (unit.first == 0) error("Too long.") else "Line ${unit.first}" } }.start(CANVAS_ROOT)
            assertEquals(listOf("Line 1"), summaries)
            assertEquals("1 of 2 gaps of A.kt could not be summarized: Too long.", statuses.last())

            runs(this) { error("No model.") }.start(CANVAS_ROOT)
            assertEquals("Could not summarize gaps of A.kt: No model.", statuses.last())
            assertEquals(2, finishes)
        }

    private fun runs(
        scope: CoroutineScope,
        progress: MutableList<Pair<Int, Int>> = mutableListOf(),
        summarizer: suspend () -> GapSummarizer,
    ) = CanvasGapRuns(
        scope,
        model,
        source = { source },
        read = { _, _ -> GapSource("src/A.kt", listOf("a", "b"), "") },
        summarizer = summarizer,
        progress = { _, run -> run { done, total -> progress += done to total } },
        onStatus = { statuses += it },
        onFinished = { finishes++ },
        context = Dispatchers.Unconfined,
    )

    private fun gapSource() = CanvasSource("a\nb", emptyList(), 0, "src/A.kt", null, gaps = listOf(GapUnit(0, 0), GapUnit(1, 1)))
}
