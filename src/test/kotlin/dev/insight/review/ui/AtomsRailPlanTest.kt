package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.review.AtomGrouping
import dev.insight.review.ReviewTopics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomsRailPlanTest {
    @Test
    fun `filtering viewed files recomputes group ranges and keeps the pending files`() {
        val viewed = CodeFile("a.kt", "/repo/a.kt", "")
        val mixed = CodeFile("b.kt", "/repo/b.kt", "")
        val pending = CodeFile("c.kt", "/repo/c.kt", "")
        val files = listOf(pending, viewed, mixed)
        val topics = ReviewTopics(files, mapOf(viewed.path to "Other", mixed.path to "Core > UI > Swing > Layout"))
        val card = AtomsContent(files, null, topics, grouping = AtomGrouping.GROUPING)

        val plan = atomsRailPlan(card, showOnlyUnviewed = true, marks = mapOf(viewed.path to true, mixed.path to null))

        assertEquals(listOf(mixed, pending), plan.outline.files)
        assertEquals(3, plan.depth)
        assertEquals(
            listOf("group:0:core", "group:1:core > ui", "group:2:core > ui > swing", "group:pending"),
            plan.items.map { it.name },
        )
        assertEquals(listOf(0..0, 0..0, 0..0, 1..1), plan.items.map { it.first..it.last })
        assertTrue(plan.items.last().placeholder)

        val ungrouped = atomsRailPlan(card, showOnlyUnviewed = true, marks = mapOf(viewed.path to true, mixed.path to true))

        assertEquals(listOf(pending), ungrouped.outline.files)
        assertEquals(0, ungrouped.depth)
        assertTrue(ungrouped.items.isEmpty())
    }
}
