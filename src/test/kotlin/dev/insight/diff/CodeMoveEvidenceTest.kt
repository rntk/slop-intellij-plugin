package dev.insight.diff

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeMoveEvidenceTest {
    @Test
    fun `evidence omits distant unchanged lines and marks only matches across hunks`() {
        val first = "val first = prepareOriginalPayload()"
        val second = "val second = calculateFinalResult()"
        val sourcePatch = "@@ -2 +1,0 @@\n-$first\n@@ -20 +18,0 @@\n-$second"
        val targetPatch = "@@ -3,0 +4 @@\n+$first\n@@ -26,0 +28 @@\n+$second"
        val sourceText =
            (1..22).joinToString("\n") {
                when (it) {
                    2 -> first
                    20 -> second
                    else -> "source context $it"
                }
            }
        val targetText =
            (1..30).joinToString("\n") {
                when (it) {
                    4 -> first
                    28 -> second
                    else -> "target context $it"
                }
            }
        val source = ReviewFile("source.kt", "/source.kt", null, "modified", sourcePatch, "source", before = sourceText)
        val target = ReviewFile("target.kt", "/target.kt", null, "modified", targetPatch, "target", after = targetText)

        val block = codeMoves(listOf(source, target), minLines = 2).blocks.single()
        val instructions = CodeMoveVerifier.question(source, target, block).instructions as JsonObject
        val removed = instructions.getAsJsonObject("removed")["code"].asString
        val added = instructions.getAsJsonObject("added")["code"].asString

        assertEquals(listOf("2 | > $first", "20 | > $second"), removed.lines().filter { " | > " in it })
        assertEquals(listOf("4 | > $first", "28 | > $second"), added.lines().filter { " | > " in it })
        assertTrue(removed, "3 |   source context 3" in removed)
        assertTrue(added, "27 |   target context 27" in added)
        assertFalse(removed, "source context 10" in removed)
        assertFalse(added, "target context 10" in added)
    }
}
