package dev.insight.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallOccurrenceTest {
    private fun occurrence(
        targets: List<Int> = emptyList(),
        unresolvedTarget: Int? = null,
        byName: Boolean = false,
        heldBy: List<Int> = emptyList(),
        choices: List<Int> = emptyList(),
        reason: String? = null,
    ) = CallOccurrence(
        owner = 0,
        scope = 0,
        filePath = "a.kt",
        startOffset = 0,
        endOffset = 1,
        expression = "f()",
        text = "f()",
        operation = CallOperation.INVOKE,
        targets = targets,
        unresolvedTarget = unresolvedTarget,
        byName = byName,
        heldBy = heldBy,
        choices = choices,
        unresolvedReason = reason,
    )

    @Test fun `status follows the number of targets`() {
        assertEquals(ResolutionStatus.UNRESOLVED, occurrence().status)
        assertEquals(ResolutionStatus.RESOLVED, occurrence(listOf(1)).status)
        assertEquals(ResolutionStatus.AMBIGUOUS, occurrence(listOf(1, 2)).status)
    }

    @Test fun `display targets prefer targets then held bindings then the unresolved boundary`() {
        assertEquals(listOf(1), occurrence(listOf(1), unresolvedTarget = 9, heldBy = listOf(5)).displayTargets)
        assertEquals(listOf(5), occurrence(unresolvedTarget = 9, heldBy = listOf(5)).displayTargets)
        assertEquals(listOf(9), occurrence(unresolvedTarget = 9).displayTargets)
        assertEquals(emptyList<Int>(), occurrence().displayTargets)
    }

    @Test fun `explanations cover each resolution case`() {
        assertTrue(occurrence(listOf(1, 2), byName = true).explanation.contains("matched 2 declaration(s) by member name"))
        assertTrue(occurrence(choices = listOf(1, 2, 3)).explanation.contains("3 declarations share this member name"))
        assertTrue(occurrence(heldBy = listOf(1)).explanation.startsWith("Calls a callable value"))
        assertEquals("why", occurrence(reason = "why").explanation)
        assertTrue(occurrence().explanation.startsWith("Implementation unknown"))
        assertTrue(occurrence(listOf(1, 2)).explanation.contains("2 candidate declarations"))
        assertTrue(occurrence(listOf(1)).explanation.contains("resolved a target declaration"))
    }
}
