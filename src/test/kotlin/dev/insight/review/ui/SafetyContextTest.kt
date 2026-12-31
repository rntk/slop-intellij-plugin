package dev.insight.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.SourceSide
import dev.insight.codereview.codeFile
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReviewDestination
import dev.insight.context.directoryScope
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.LineSide
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyLocation
import javax.swing.JPanel

@Suppress("ktlint:standard:function-naming")
class SafetyContextTest : BasePlatformTestCase() {
    private val code = codeFile("src/A.kt", "one\ntwo\nthree\nfour\n")
    private val diff =
        ReviewFile(
            "src/New.kt",
            "/p/src/New.kt",
            "src/Old.kt",
            "renamed",
            "@@ -1,3 +1,3 @@\n keep\n-old key\n+new key\n end\n",
            "v1",
            "keep\nold key\nend\n",
            "keep\nnew key\nend\n",
        )
    private val owner =
        JPanel().also { panel ->
            ReviewCodeNavigation.useContext(panel) {
                ContextData().put(ContextKeys.REVIEW_DESTINATIONS, mapOf(ReviewDestination.ATOMS to {}))
            }
        }

    private fun pick(vararg places: SafetyPlace): ContextPick = captureSafetyPick(project, owner, places.toList())!!()!!

    private fun place(
        file: ReviewSource,
        lines: IntRange?,
        side: LineSide = LineSide.AFTER,
    ) = SafetyPlace(file, "Finding: key") { SafetyLocation(file.path, lines, side) }

    private fun ContextPick.chosen(): CodeContext = candidates[defaultIndex]

    fun `test a finding picks its lines and keeps the views of the review`() {
        val pick = pick(place(code, 2..3))
        assertEquals(ContextScopeKind.SELECTION, pick.chosen().kind)
        assertEquals("Finding: key", pick.chosen().label)
        assertEquals(2..3, pick.chosen().lines)
        assertEquals("two\nthree", pick.chosen().text)
        assertTrue(pick.candidates.any { it.kind == ContextScopeKind.FILE })
        assertEquals(setOf(ReviewDestination.ATOMS), pick.data[ContextKeys.REVIEW_DESTINATIONS]?.keys)
    }

    fun `test a finding on a removed line picks the old side`() {
        val chosen = pick(place(diff, 2..2, LineSide.BEFORE)).chosen()
        assertEquals(SourceSide.BEFORE, chosen.side)
        assertEquals("old key", chosen.text)
        assertEquals("new key", pick(place(diff, 2..2)).chosen().text)
    }

    fun `test a finding without a usable line picks the file`() {
        for (lines in listOf(null, 40..41)) {
            assertEquals(ContextScopeKind.FILE, pick(place(code, lines)).chosen().kind)
            assertEquals(ContextScopeKind.FILE_DIFF, pick(place(diff, lines)).chosen().kind)
        }
    }

    fun `test the rows of a check are mapped to lines of the file`() {
        // Row 3 of the patch is the removed line 2.
        val chosen = pick(safetyEvidencePlace(diff, "Check: key?", 3..3)).chosen()
        assertEquals(2..2, chosen.lines)
        assertEquals(SourceSide.BEFORE, chosen.side)
        assertEquals("Check: key?", chosen.label)
    }

    fun `test several files are picked together`() {
        val other = codeFile("src/B.kt", "b\n")
        val pick = pick(place(code, 2..2), place(other, 1..1), place(other, null))
        assertEquals(listOf("src/A.kt", "src/B.kt"), pick.candidates.single().files)
        assertEquals("2 files", pick.candidates.single().label)
        assertEquals(listOf(2..2, null), pick.data[ContextKeys.LINKED_FILES]!!.map { it.lines })
        assertEquals(setOf(ReviewDestination.ATOMS), pick.data[ContextKeys.REVIEW_DESTINATIONS]?.keys)
        assertNull(captureSafetyPick(project, owner, emptyList()))
    }

    fun `test a row of evidence is a place in the code`() {
        val evidence = checkNotNull(SafetyEvidence.of(diff))
        assertNull("The hunk header is no code", safetyCodeLocation(evidence, 1, 0))
        val removed = checkNotNull(safetyCodeLocation(evidence, 3, 5))
        assertEquals("src/Old.kt" to SourceSide.BEFORE, removed.path to removed.side)
        assertEquals("The marker is not part of the line", 2 to 4, removed.line to removed.column)
        assertNull("The old path is not the file on disk", removed.absolutePath)
        val added = checkNotNull(safetyCodeLocation(evidence, 4, 0))
        assertEquals("src/New.kt" to SourceSide.AFTER, added.path to added.side)
        assertEquals(0, added.column)
    }

    fun `test a scope is named by its directory or files`() {
        val files = listOf(code, codeFile("src/B.kt", "b\n"))
        assertEquals(SafetyFileScope("src/", setOf("src/A.kt", "src/B.kt")), safetyFileScope(directoryScope("src", files)))
        assertEquals("src/A.kt", safetyFileScope(pick(place(code, 2..2)).chosen()).label)
        assertEquals("2 files", safetyFileScope(pick(place(code, null), place(files[1], null)).chosen()).label)
    }
}
