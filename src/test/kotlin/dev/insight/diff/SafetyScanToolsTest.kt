package dev.insight.diff

import dev.insight.agent.ExtractionState
import dev.insight.agent.FileTrace
import dev.insight.agent.SourceSide
import dev.insight.agent.TraceFile
import dev.insight.agent.TraceKey
import dev.insight.agent.extractEvidence
import dev.insight.agent.traceLineRanges
import dev.insight.codereview.CodeRange
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeReadResult
import dev.insight.codereview.codeSearchResult
import dev.insight.codereview.codeSnapshot
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmRole
import dev.insight.model.ReviewFile
import dev.insight.review.LineSide
import dev.insight.review.safety.SafetyLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the tools of a safety scan show must be recognised as read, or the scan could not say what the model used. */
class SafetyScanToolsTest {
    private val text = "one\n    two(1)\nthree\n"
    private val changed =
        ReviewFile(
            "a.kt",
            "/p/a.kt",
            null,
            "modified",
            "@@ -1,3 +1,3 @@\n one\n-    old(1)\n+    two(1)\n three\n",
            "print",
            before = "one\n    old(1)\nthree\n",
            after = text,
        )

    /** The lines of each text the tool [result] is recognised to show. */
    private fun recognised(
        result: String,
        file: TraceFile,
    ): Map<TraceKey, List<IntRange>> {
        val documents = FileTrace("").apply { register(listOf(file)) }.snapshot().documents
        return extractEvidence(listOf(LlmMessage(LlmRole.TOOL, result)), ExtractionState(documents, 1, emptyMap(), emptyMap()))
            .evidence
            .mapValues { (key, ranges) -> traceLineRanges(documents.getValue(key), ranges).map { it.lines } }
    }

    private val changedFile = TraceFile("a.kt", patch = changed.patch, before = changed.before, after = changed.after)

    @Test fun `reads and searches of the reviewed code are recognised`() {
        val snapshot = codeSnapshot(codeFile("a.kt", text))
        val file = TraceFile("a.kt", source = text)
        val source = TraceKey("a.kt", "Source")
        assertEquals(mapOf(source to listOf(1..2)), recognised(codeReadResult(snapshot, listOf(CodeRange("a.kt", 1, 2))), file))
        assertEquals(mapOf(source to listOf(2..2)), recognised(codeSearchResult(snapshot, "two", false, "", null, 0) {}, file))
    }

    @Test fun `reads and searches of a diff are recognised on their side`() {
        val patch = recognised(diffReadResult(listOf(changed), 0), changedFile)
        assertEquals(listOf(1..5), patch[TraceKey("a.kt", "Diff")])
        val before = recognised(diffSourceResult(changed, SourceSide.BEFORE, 2, 3), changedFile)
        assertEquals(mapOf(TraceKey("a.kt", "Before") to listOf(2..3)), before)
        val after = recognised(diffSourceResult(changed, SourceSide.AFTER, 1, 1), changedFile)
        assertEquals(mapOf(TraceKey("a.kt", "After") to listOf(1..1)), after)
        val removed = recognised(diffSearchResult(listOf(changed), DiffSearch("old")), changedFile)
        assertEquals(mapOf(TraceKey("a.kt", "Before") to listOf(2..2)), removed)
        val added = recognised(diffSearchResult(listOf(changed), DiffSearch("two")), changedFile)
        assertEquals(mapOf(TraceKey("a.kt", "After") to listOf(2..2)), added)
    }

    @Test fun `navigation only expands the beginning of a very large finding`() {
        val location = SafetyLocation("a.kt", 2..Int.MAX_VALUE)
        val trace = safetyFindingTrace(changed, location)!!
        assertEquals((2..4001).toList(), trace.after)
        assertEquals(2..Int.MAX_VALUE, location.lines)
    }

    @Test fun `a finding opens on its side unless the diff shows only the patch`() {
        val removed = SafetyLocation("a.kt", 2..3, LineSide.BEFORE)
        val trace = safetyFindingTrace(changed, removed)!!
        assertEquals(listOf(2, 3), trace.before)
        assertEquals(emptyList<Int>(), trace.after)
        assertEquals(listOf(2), safetyFindingTrace(changed, SafetyLocation("a.kt", 2..2))!!.after)
        assertNull(safetyFindingTrace(changed, SafetyLocation("a.kt", null)))
        assertNull(safetyFindingTrace(changed.copy(before = null), removed))
    }
}
