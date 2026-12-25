package dev.insight.diff

import dev.insight.agent.SourceSide
import dev.insight.model.ReviewFile
import dev.insight.review.EvidenceLine
import dev.insight.review.LineSide
import dev.insight.review.WallLine
import dev.insight.review.wall.WALL_MAX_LINES
import dev.insight.review.wall.WALL_MAX_SKIM_LINES
import dev.insight.review.wall.wallLoadMoreLines
import dev.insight.review.wall.wallSkimBlock
import dev.insight.review.wall.wallTargetRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffsWallModelTest {
    private fun file(
        path: String,
        patch: String,
        previousPath: String? = null,
    ) = ReviewFile(path, "/$path", previousPath, "modified", patch, path)

    @Test
    fun linesKeepTheirMarkersAndNumberBothSides() {
        val lines = wallLines("@@ -3,3 +3,3 @@ fun a()\n same\n-old\n+new\n\tend\n[After: no newline at end of file]\n")
        assertEquals(
            listOf(
                WallLine.Kind.HUNK,
                WallLine.Kind.CONTEXT,
                WallLine.Kind.REMOVED,
                WallLine.Kind.ADDED,
                WallLine.Kind.CONTEXT,
                WallLine.Kind.NOTE,
            ),
            lines.map { it.kind },
        )
        assertEquals("@@ -3,3 +3,3 @@ fun a()", lines[0].text)
        assertEquals(WallLine(WallLine.Kind.CONTEXT, " same", 3, 3), lines[1])
        assertEquals(WallLine(WallLine.Kind.REMOVED, "-old", old = 4), lines[2])
        assertEquals(WallLine(WallLine.Kind.ADDED, "+new", new = 4), lines[3])
        // A tab-led line is context; tabs are expanded so monospace columns line up.
        assertEquals(WallLine(WallLine.Kind.CONTEXT, "    end", 5, 5), lines[4])
    }

    @Test
    fun diffContextTargetsTheSelectedSideWhenLineNumbersOverlap() {
        val patch = "@@ -4 +4 @@\n-old\n+new\n"
        val rows = wallLines(patch)
        assertEquals(setOf(1), wallTargetRow(rows, 4..4, SourceSide.BEFORE)?.highlightedRows)
        assertEquals(setOf(2), wallTargetRow(rows, 4..4, SourceSide.AFTER)?.highlightedRows)
        assertEquals(1, wallPatchTargetRow(patch, 4, SourceSide.BEFORE))
        assertEquals(2, wallPatchTargetRow(patch, 4, SourceSide.AFTER))
    }

    @Test
    fun textBeforeTheFirstHunkIsANote() {
        val lines = wallLines("diff --git a/x b/x\n--- a/x\n+++ b/x\n@@ -1 +1 @@\n-a\n+b\n")
        assertEquals(
            listOf(
                WallLine.Kind.NOTE,
                WallLine.Kind.NOTE,
                WallLine.Kind.NOTE,
                WallLine.Kind.HUNK,
                WallLine.Kind.REMOVED,
                WallLine.Kind.ADDED,
            ),
            lines.map { it.kind },
        )
    }

    @Test
    fun blockCountsChangesTitlesRenamesAndCapsLines() {
        val patch = "@@ -1,2 +1,3 @@\n-a\n+b\n+c\n d\n"
        val block = wallBlock(file("src/New.kt", patch, previousPath = "src/Old.kt"), maxLines = 3)
        assertEquals("src/New.kt", block.path)
        assertEquals("src/Old.kt → src/New.kt", block.title)
        assertEquals("+2 −1", block.stats)
        assertEquals(3, block.lines.size)
        assertEquals(2, block.hiddenLines)
        // The skim column shows the cut rows too.
        assertEquals(listOf("+c", " d"), block.more.map { it.text })
        val skim =
            dev.insight.review.wall
                .wallSkimBlock(block)
        assertEquals(5, skim.lines.size)
        assertEquals(0, skim.hiddenLines)
        assertEquals("src/A.kt", wallBlock(file("src/A.kt", patch, previousPath = "src/A.kt")).title)
        assertEquals(0, wallBlock(file("src/A.kt", patch)).hiddenLines)
    }

    @Test
    fun oversizedPatchCapsMaterializedLinesWhileCountingFullStatsAndHiddenLines() {
        val totalAdded = WALL_MAX_SKIM_LINES + 50
        val totalRemoved = 10
        val patch =
            buildString {
                append("@@ -1,$totalRemoved +1,$totalAdded @@\n")
                repeat(totalRemoved) { append("-old $it\n") }
                repeat(totalAdded) { append("+new $it\n") }
            }
        val block = wallBlock(file("huge.kt", patch))
        val totalLines = 1 + totalRemoved + totalAdded
        assertEquals(WALL_MAX_LINES, block.lines.size)
        assertEquals(WALL_MAX_SKIM_LINES - WALL_MAX_LINES, block.more.size)
        assertEquals(totalLines - WALL_MAX_LINES, block.hiddenLines)
        assertEquals("+$totalAdded −$totalRemoved", block.stats)
        assertNotNull(block.loadMore)

        val skim = wallSkimBlock(block)
        assertEquals(WALL_MAX_SKIM_LINES, skim.lines.size)
        assertEquals(totalLines - WALL_MAX_SKIM_LINES, skim.hiddenLines)
        assertNotNull(skim.loadMore)

        val expanded = wallLoadMoreLines(skim)
        assertEquals(totalLines, expanded.lines.size)
        assertEquals(0, expanded.hiddenLines)
        assertNull(expanded.loadMore)
    }

    @Test
    fun locatesSmallNewLineNumberAfterManyDeletionsUsingHunkCoordinates() {
        val deletedRows = 2_200
        val patch =
            buildString {
                append("@@ -1,$deletedRows +1,15 @@\n")
                repeat(deletedRows) { i -> append("-removed ${i + 1}\n") }
                repeat(15) { i -> append("+added ${i + 1}\n") }
            }
        val rf = file("deleted_heavy.kt", patch)
        val block = wallBlock(rf)
        // Old-side line 12 sits inside the initial 400-line prefix, while new-side line 12 sits well past WALL_MAX_SKIM_LINES
        // and past targetLine * 2 + 100 (12 * 2 + 100 = 124).
        val expectedNewRow = 1 + deletedRows + 11
        assertEquals(expectedNewRow, wallPatchTargetRow(patch, 12))
        assertEquals(100, wallPatchTargetRow(patch, 100))
        assertNull(wallPatchTargetRow(patch, 9_999))

        val expanded = wallExpandDiffBlock(rf, block, targetLine = 12)
        assertNotNull(expanded)
        val hit = wallTargetRow(expanded!!.lines, 12..12)!!
        assertTrue(hit.exact)
        assertEquals(expectedNewRow, hit.rowIndex)
        assertEquals("+added 12", expanded.lines[hit.rowIndex].text)

        // Already shown line or missing line requires no expansion.
        assertNull(wallExpandDiffBlock(rf, expanded, targetLine = 12))
        assertNull(wallExpandDiffBlock(rf, block, targetLine = 9_999))
    }

    @Test
    fun `a wall row highlights its own line in the native diff only when both sides have text`() {
        val file = ReviewFile("a.kt", "/a.kt", null, "modified", "", "1", "before", "after")
        val added = WallLine(WallLine.Kind.ADDED, "+val x", null, 7)
        assertEquals(EvidenceLine(LineSide.AFTER, 7, "val x", '+', diff = true), wallDiffEvidence(file, added))
        assertEquals(
            EvidenceLine(LineSide.BEFORE, 3, "old", '-', diff = true),
            wallDiffEvidence(file, WallLine(WallLine.Kind.REMOVED, "-old", 3, null)),
        )
        assertNull(wallDiffEvidence(file, null))
        assertNull(wallDiffEvidence(file, WallLine(WallLine.Kind.HUNK, "@@ -1 +1 @@")))
        assertNull(wallDiffEvidence(file.copy(before = null), added))
        assertNull(wallDiffEvidence(file.copy(after = null), added))
    }
}
