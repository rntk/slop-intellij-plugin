package dev.insight.review.ui

import dev.insight.review.TreeRailCard
import dev.insight.review.TreeRailMode
import dev.insight.review.TreeRailModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TreeRailSelectionTest {
    private val core = TreeRailCard("0:core", "Core", "Core", "Core", 0, setOf("a.kt"), null)
    private val ui = TreeRailCard("0:ui", "UI", "UI", "UI", 0, setOf("b.kt"), null)
    private val model = TreeRailModel(TreeRailMode.TOPICS, 1, 1, listOf(core, ui), emptyMap(), emptyMap())
    private val remembered = TreeBoardViewState().apply { selectedRailKey = core.key }

    @Test
    fun `hover takes over from the selection only while the rail shows`() {
        val selection = TreeRailSelection(model, remembered) { true }
        assertEquals(core, selection.activeCard)

        selection.hover(ui)
        assertEquals(ui, selection.activeCard)

        selection.show(false)
        assertNull(selection.activeCard)
        assertNull(selection.hovered)
        assertEquals(emptyMap<String, Int>(), selection.fileOrder)
        assertEquals(false, remembered.showRail)
        assertEquals(core.key, selection.selectedKey)
    }

    @Test
    fun `a remembered card that no longer exists is not selected`() {
        remembered.selectedRailKey = "0:gone"

        assertNull(TreeRailSelection(model, remembered) { true }.selectedKey)
    }
}
