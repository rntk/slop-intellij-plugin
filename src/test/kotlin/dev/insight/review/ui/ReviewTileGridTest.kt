package dev.insight.review.ui

import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.insight.testing.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.DefaultKeyboardFocusManager
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.accessibility.AccessibleAction
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants

class ReviewTileGridTest {
    private val opened = mutableListOf<String>()

    private fun grid(
        count: Int = 3,
        hint: (Int) -> String = { "Hint $it" },
    ): ReviewTileGrid = ReviewTileGrid((1..count).map { i -> ReviewTile("t$i", "Tile $i", hint(i)) { opened += "t$i" } })

    private fun labels(c: Component): List<String> = descendants(c).filterIsInstance<JLabel>().map { it.text }

    private fun twoColumnWidth(): Int = 2 * JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH) + JBUI.scale(ReviewTileGrid.TILE_GAP)

    private fun triggerKey(
        component: JComponent,
        keyCode: Int,
        modifiers: Int = 0,
    ) {
        val stroke = KeyStroke.getKeyStroke(keyCode, modifiers)
        val key = component.getInputMap(JComponent.WHEN_FOCUSED).get(stroke)
        assertTrue("Expected key binding for $stroke", key != null)
        val action = component.actionMap.get(key)
        assertTrue("Expected action for $key", action != null)
        action.actionPerformed(ActionEvent(component, ActionEvent.ACTION_PERFORMED, key.toString()))
    }

    @Test
    fun tileComponentsAreNamedAndAccessible() {
        val g = grid()
        assertEquals(listOf("t1", "t2", "t3"), g.tileComponents.keys.toList())
        for (t in g.tiles) {
            val c = g.tileComponents.getValue(t.id)
            assertEquals("review-tile-${t.id}", c.name)
            assertEquals(t.title, c.accessibleContext.accessibleName)
            assertTrue(g.isTileEnabled(t.id))
        }
    }

    @Test
    fun clickOpensEnabledTileOnly() {
        val g = grid()
        g.click("t2")
        assertEquals(listOf("t2"), opened)
        g.setTileEnabled("t2", false, "Not ready")
        assertFalse(g.isTileEnabled("t2"))
        assertEquals("Not ready", g.tileComponents.getValue("t2").toolTipText)
        g.click("t2")
        assertEquals(listOf("t2"), opened)
        g.setTileEnabled("t2", true)
        assertEquals("Hint 2", g.tileComponents.getValue("t2").toolTipText)
        g.click("t2")
        assertEquals(listOf("t2", "t2"), opened)
    }

    @Test
    fun statsAreRenderedAndReplaced() {
        val g = grid()
        val tile = g.tileComponents.getValue("t1")
        assertTrue(labels(tile).isEmpty())
        g.setStats("t1", listOf(ReviewTileStat("12", "files"), ReviewTileStat("3", "topics")))
        assertEquals(listOf("12", "files", "3", "topics"), labels(tile))
        g.setStats("t1", listOf(ReviewTileStat("7", "files")))
        assertEquals(listOf("7", "files"), labels(tile))
        g.setStats("t1", emptyList())
        assertTrue(labels(tile).isEmpty())
        assertTrue(labels(g.tileComponents.getValue("t2")).isEmpty())
    }

    @Test
    fun statsWithTheSameLabelsUpdateTheirValuesInPlace() {
        val g = grid()
        val tile = g.tileComponents.getValue("t1")
        g.setStats("t1", listOf(ReviewTileStat("12", "files"), ReviewTileStat("3", "topics")))
        val shown = descendants(tile).filterIsInstance<JLabel>()
        g.setStats("t1", listOf(ReviewTileStat("12", "files"), ReviewTileStat("3", "topics")))
        g.setStats("t1", listOf(ReviewTileStat("13", "files"), ReviewTileStat("4", "topics")))
        assertEquals(listOf("13", "files", "4", "topics"), labels(tile))
        assertEquals(shown, descendants(tile).filterIsInstance<JLabel>())
        assertTrue(tile.accessibleContext.accessibleDescription.contains("13 files, 4 topics"))
    }

    @Test
    fun tilesWrapToRowsOfEqualHeight() {
        val g = grid(3) { if (it == 1) "A much longer hint ".repeat(12) else "Short" }
        g.setSize(twoColumnWidth(), 1000)
        g.doLayout()
        val a = g.tileComponents.getValue("t1")
        val b = g.tileComponents.getValue("t2")
        val c = g.tileComponents.getValue("t3")
        assertEquals(a.y, b.y)
        assertTrue(b.x > a.x)
        assertTrue(c.y > a.y)
        assertEquals(a.height, b.height)
        assertTrue(a.width <= JBUI.scale(ReviewTileGrid.MAX_TILE_WIDTH))
        assertTrue(a.width >= JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH))
    }

    @Test
    fun preferredHeightGrowsWhenNarrower() {
        val g = grid(4) { "Some explanatory words that need wrapping in a narrow tile ".repeat(3) }
        g.setSize(4 * JBUI.scale(ReviewTileGrid.MAX_TILE_WIDTH), 10)
        g.invalidate()
        val wide = g.preferredSize.height
        g.setSize(JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH), 10)
        g.invalidate()
        val narrow = g.preferredSize.height
        assertTrue("narrow=$narrow wide=$wide", narrow > wide)
    }

    @Test
    fun scrollableTracksWidthOnly() {
        val g = grid()
        assertTrue(g.scrollableTracksViewportWidth)
        assertFalse(g.scrollableTracksViewportHeight)
    }

    @Test
    fun footerRendersAtBottomWithoutTriggeringTileOpen() {
        val checkbox = JCheckBox("Record API logs")
        val tile = ReviewTile("t1", "API logs", "Inspect raw traffic", footer = checkbox) { opened += "t1" }
        val g = ReviewTileGrid(listOf(tile))
        g.setSize(twoColumnWidth(), 1000)
        g.doLayout()

        val card = g.tileComponents.getValue("t1")
        card.doLayout()
        assertTrue(checkbox.parent === card)
        assertTrue(checkbox.width > 0 && checkbox.height > 0)
        assertTrue(checkbox.x + checkbox.width <= card.width)
        assertTrue(checkbox.y + checkbox.height <= card.height)
        assertTrue(card.height >= g.preferredSize.height)

        checkbox.doClick()
        assertTrue(checkbox.isSelected)
        assertTrue(opened.isEmpty())

        g.setTileEnabled("t1", false, "Disabled")
        assertFalse(checkbox.isEnabled)
        g.setTileEnabled("t1", true)
        assertTrue(checkbox.isEnabled)

        g.click("t1")
        assertEquals(listOf("t1"), opened)
    }

    @Test
    fun preferredFocusTargetPrefersFocusedThenSelectedThenFirstEnabled() {
        val g = grid(4)
        assertSame(g.tileComponents.getValue("t1"), g.preferredFocusTarget())

        g.setTileEnabled("t1", false)
        assertSame(g.tileComponents.getValue("t2"), g.preferredFocusTarget())

        g.setSelected("t3")
        assertSame(g.tileComponents.getValue("t3"), g.preferredFocusTarget())

        assertTrue(g.focusTile("t4"))
        assertEquals("t4", g.focusedId)
        assertSame(g.tileComponents.getValue("t4"), g.preferredFocusTarget())

        assertFalse(g.focusTile("t1"))
        assertEquals("t4", g.focusedId)
    }

    @Test
    fun keyboardNavigationMovesAcrossRowsAndActivatesWithEnterAndSpace() {
        val g = grid(5)
        g.setSize(twoColumnWidth(), 1000)
        g.doLayout()

        // t1 t2
        // t3 t4
        // t5
        g.setTileEnabled("t2", false)
        assertTrue(g.focusTile("t1"))

        triggerKey(g.tileComponents.getValue("t1"), KeyEvent.VK_RIGHT)
        assertEquals("t3", g.focusedId)

        triggerKey(g.tileComponents.getValue("t3"), KeyEvent.VK_LEFT)
        assertEquals("t1", g.focusedId)

        // Wrap backwards from first to last enabled (t5)
        triggerKey(g.tileComponents.getValue("t1"), KeyEvent.VK_LEFT)
        assertEquals("t5", g.focusedId)

        // Wrap forwards from last to first enabled (t1)
        triggerKey(g.tileComponents.getValue("t5"), KeyEvent.VK_RIGHT)
        assertEquals("t1", g.focusedId)

        // Down from t1 -> t3, then Down -> t5, then Up -> t3
        triggerKey(g.tileComponents.getValue("t1"), KeyEvent.VK_DOWN)
        assertEquals("t3", g.focusedId)
        triggerKey(g.tileComponents.getValue("t3"), KeyEvent.VK_DOWN)
        assertEquals("t5", g.focusedId)
        triggerKey(g.tileComponents.getValue("t5"), KeyEvent.VK_UP)
        assertEquals("t3", g.focusedId)

        // End / Home / PageDown / PageUp
        triggerKey(g.tileComponents.getValue("t3"), KeyEvent.VK_END)
        assertEquals("t5", g.focusedId)
        triggerKey(g.tileComponents.getValue("t5"), KeyEvent.VK_HOME)
        assertEquals("t1", g.focusedId)
        triggerKey(g.tileComponents.getValue("t1"), KeyEvent.VK_PAGE_DOWN)
        assertEquals("t5", g.focusedId)
        triggerKey(g.tileComponents.getValue("t5"), KeyEvent.VK_PAGE_UP)
        assertEquals("t1", g.focusedId)

        // Enter & Space activate
        triggerKey(g.tileComponents.getValue("t1"), KeyEvent.VK_ENTER)
        triggerKey(g.tileComponents.getValue("t1"), KeyEvent.VK_SPACE)
        assertEquals(listOf("t1", "t1"), opened)
    }

    @Test
    fun keyboardNavigationScrollsOffscreenTileIntoView() {
        val g = grid(8)
        val scroll =
            JBScrollPane(
                g,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
            )
        val width = twoColumnWidth()
        scroll.setSize(width, JBUI.scale(150))
        scroll.doLayout()
        scroll.viewport.setSize(width, JBUI.scale(150))
        g.setSize(width, g.preferredSize.height)
        g.doLayout()

        assertEquals(0, scroll.viewport.viewPosition.y)
        assertTrue(g.focusTile("t1"))
        triggerKey(g.tileComponents.getValue("t1"), KeyEvent.VK_END)
        assertEquals("t8", g.focusedId)
        assertTrue("Expected viewport to scroll down for bottom tile", scroll.viewport.viewPosition.y > 0)
    }

    @Test
    fun crossGridBoundaryCallbacksAndColumnNearest() {
        val topGrid = grid(4)
        val bottomGrid =
            ReviewTileGrid(
                (1..2).map { i -> ReviewTile("b$i", "Bottom $i", "Hint $i") { opened += "b$i" } },
            )
        val w = twoColumnWidth()
        topGrid.setSize(w, 1000)
        topGrid.doLayout()
        bottomGrid.setSize(w, 1000)
        bottomGrid.doLayout()

        topGrid.onMovePastBottom = { cx -> bottomGrid.focusColumnNearest(cx, fromTop = true) }
        bottomGrid.onMovePastTop = { cx -> topGrid.focusColumnNearest(cx, fromTop = false) }

        assertTrue(topGrid.focusTile("t4"))
        triggerKey(topGrid.tileComponents.getValue("t4"), KeyEvent.VK_DOWN)
        assertEquals("b2", bottomGrid.focusedId)

        triggerKey(bottomGrid.tileComponents.getValue("b2"), KeyEvent.VK_UP)
        assertEquals("t4", topGrid.focusedId)
    }

    @Test
    fun disablingFocusedTileShiftsFocusToNextEnabled() {
        val g = grid(3)
        assertTrue(g.focusTile("t2"))
        assertEquals("t2", g.focusedId)
        g.setTileEnabled("t2", false, "Disabled")
        assertEquals("t3", g.focusedId)
        g.setTileEnabled("t3", false, "Disabled")
        assertEquals("t1", g.focusedId)
        g.setTileEnabled("t1", false, "Disabled")
        assertNull(g.focusedId)
    }

    @Test
    fun disablingTheFocusedTileHandsFocusOnWithinTheGrid() {
        val g = grid(3)
        val card = g.tileComponents.getValue("t2")
        val previous = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        KeyboardFocusManager.setCurrentKeyboardFocusManager(
            object : DefaultKeyboardFocusManager() {
                override fun getFocusOwner() = card
            },
        )
        try {
            assertSame(g.tileComponents.getValue("t3"), g.focusHandoff(listOf("t2")))
            assertSame(g.tileComponents.getValue("t1"), g.focusHandoff(listOf("t2", "t3")))
            assertSame(g, g.focusHandoff(listOf("t1", "t2", "t3")))
            assertNull(g.focusHandoff(listOf("t1")))
        } finally {
            KeyboardFocusManager.setCurrentKeyboardFocusManager(previous)
        }
    }

    @Test
    fun tileAccessibilityExposesPushButtonRoleStateAndAction() {
        val g = ReviewTileGrid(listOf(ReviewTile("t1", "Summaries", "Read summaries") { opened += "t1" }), accessibleName = "Views")
        assertEquals("Views", g.accessibleContext.accessibleName)

        val card = g.tileComponents.getValue("t1")
        val ctx = card.accessibleContext
        assertEquals(AccessibleRole.PUSH_BUTTON, ctx.accessibleRole)
        assertEquals("Summaries", ctx.accessibleName)
        assertTrue(ctx.accessibleDescription.contains("1 of 1"))
        assertTrue(ctx.accessibleStateSet.contains(AccessibleState.ENABLED))
        assertNull(g.selectedId)
        assertFalse(ctx.accessibleStateSet.contains(AccessibleState.SELECTED))

        g.setSelected("t1")
        assertEquals("t1", g.selectedId)
        assertTrue(ctx.accessibleStateSet.contains(AccessibleState.SELECTED))
        g.setSelected(null)
        assertNull(g.selectedId)
        assertFalse(ctx.accessibleStateSet.contains(AccessibleState.SELECTED))
        g.setSelected("t1")

        val action: AccessibleAction = ctx.accessibleAction
        assertEquals(1, action.accessibleActionCount)
        assertEquals("Open Summaries", action.getAccessibleActionDescription(0))
        assertTrue(action.doAccessibleAction(0))
        assertEquals(listOf("t1"), opened)

        g.setTileEnabled("t1", false, "No files")
        assertFalse(ctx.accessibleStateSet.contains(AccessibleState.ENABLED))
        assertFalse(action.doAccessibleAction(0))
    }
}
