package dev.insight.review

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ToolInputException
import dev.insight.codereview.CodeReviewState
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import dev.insight.model.CodeFile
import dev.insight.model.SummaryKind
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CapturedReviewContextTest : BasePlatformTestCase() {
    private val state = CodeReviewState().apply { update(codeSnapshot(codeFile("src/A.kt", "fun a() = 1\n"))) }
    private val changes = mutableListOf<ReviewContextChange>()
    private var closed = false

    private fun context(): CapturedReviewContext<CodeFile> =
        object : CapturedReviewContext<CodeFile>(state, state.revision, { closed }, { changes += it }) {
            override suspend fun addNotes(notes: List<ReviewNote>): String = ""
        }

    /** Runs [block] off the event thread while the test dispatches the events its EDT switches need. */
    private fun <T> run(block: suspend () -> T): T {
        var result: Result<T>? = null
        val thread = Thread { result = runCatching { runBlockingWithTimeout { withContext(Dispatchers.Default) { block() } } } }
        thread.start()
        PlatformTestUtil.waitWithEventsDispatching("The turn should finish", { result != null }, 20)
        return result!!.getOrThrow()
    }

    fun testGroupingToolsUpdateTheLiveReviewAndReportEachChange() {
        val context = context()
        val started = run { context.startGrouping() }
        assertEquals(state.grouping, started)

        val assigned = run { context.assignGrouping("src/A.kt", "Core > Input") }
        assertEquals("Core > Input", assigned.labels["src/A.kt"])
        assertEquals("Core > Input", state.grouping.labels["src/A.kt"])

        val summaries = run { context.startGroupingSummaries() }
        assertEquals(state.groupingSummaries, summaries)
        val file = summaries.tree.nodes.single { it.kind == SummaryKind.FILE }
        run { context.summarizeGrouping(mapOf(file.id to Summary.plain("Returns one."))) }
        assertEquals("Returns one.", state.groupingSummaries.summary(file.id)?.text)

        assertEquals(
            listOf(
                ReviewContextChange.GROUPING_STARTED,
                ReviewContextChange.GROUPING_ASSIGNED,
                ReviewContextChange.GROUPING_SUMMARIES_STARTED,
                ReviewContextChange.SUMMARIES_SAVED,
            ),
            changes,
        )
    }

    fun testAClosedReviewRejectsGroupingWithoutChangingIt() {
        val context = context()
        closed = true

        val failure = runCatching { run { context.assignGrouping("src/A.kt", "Core") } }.exceptionOrNull()

        assertTrue(failure.toString(), failure is ToolInputException)
        assertEquals("This review is closed", failure!!.message)
        assertEmpty(changes)
        assertNull(state.grouping.labels["src/A.kt"])
    }
}
