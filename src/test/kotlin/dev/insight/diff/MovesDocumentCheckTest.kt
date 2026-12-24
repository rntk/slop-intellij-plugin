package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MovesDocumentCheckTest {
    private val blocks = listOf("B.kt", "B.kt", "C.kt", "D.kt").mapIndexed { index, to -> block(to, index * 10 + 1) }
    private val checks = mutableMapOf<MoveSelection, MoveCheck>()

    private fun block(
        to: String,
        line: Int,
    ) = MovedBlock("A.kt", to, line..line + 4, line..line + 4, 5)

    private fun read(selected: MovedBlock? = null) = MovesDocumentCheck.of(blocks, selected, checks::get)

    private fun done(vararg verdicts: Pair<MovedBlock, Double>) =
        MoveCheck.Done(verdicts.associate { (block, moved) -> block to MoveVerdict(moved, null) }, verdicts.size)

    @Test
    fun summaryCountsOnlyAnsweredBlocks() {
        assertNull(read().text)
        checks[blocks[0].selection] = done(blocks[0] to 0.9, blocks[1] to 0.1)
        checks[blocks[2].selection] = MoveCheck.Checking
        checks[blocks[3].selection] = MoveCheck.Failed("No connection")
        assertEquals("1 of 2 likely moved · 2 not verified", read().text)

        checks[blocks[2].selection] = done(blocks[2] to 0.9)
        checks[blocks[3].selection] = done(blocks[3] to 0.9)
        assertEquals("3 of 4 likely moved", read().text)
    }

    @Test
    fun summaryWithoutAnyAnswerJudgesNoBlock() {
        checks[blocks[0].selection] = MoveCheck.Done(emptyMap(), 2, listOf(blocks[0], blocks[1]))
        assertEquals("4 not verified", read().text)
    }

    @Test
    fun tooltipIsTheSelectedMovesOwnError() {
        checks[blocks[2].selection] = MoveCheck.Failed("No connection")
        checks[blocks[3].selection] = MoveCheck.Failed("Diff unavailable")
        assertEquals("No connection", read(blocks[2]).tooltip)
        assertEquals("Diff unavailable", read(blocks[3]).tooltip)
        assertEquals("No connection", read().tooltip)
        assertEquals(CheckTone.ERROR, read().tone)
    }
}
