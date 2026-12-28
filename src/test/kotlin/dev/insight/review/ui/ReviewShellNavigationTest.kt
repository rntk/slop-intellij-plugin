package dev.insight.review.ui

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewVocabulary
import dev.insight.ui.focusTarget
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.KeyStroke

class ReviewShellNavigationTest : FileEditorManagerTestCase() {
    fun testReviewHubPreferredFocusAndCrossGridVerticalNavigation() {
        val hub = ReviewHubScreen(project, ReviewVocabulary.CODE, {})
        val grid =
            ReviewTileGrid(
                listOf(
                    ReviewTile("a", "A", "Hint A") {},
                    ReviewTile("b", "B", "Hint B") {},
                ),
            )
        val manager = FileEditorManager.getInstance(project)
        try {
            assertSame(hub.toolsGrid.preferredFocusTarget(), hub.page.focusTarget())
            hub.showReview(JBScrollPane(grid))
            val width = 2 * JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH) + JBUI.scale(ReviewTileGrid.TILE_GAP)
            grid.setSize(width, 400)
            grid.doLayout()
            hub.toolsGrid.setSize(width, 400)
            hub.toolsGrid.doLayout()

            hub.open(focus = false)
            val editor = manager.getEditors(hub.file).filterIsInstance<ReviewCanvasEditor>().single()
            assertSame(grid.tileComponents.getValue("a"), editor.preferredFocusedComponent)

            assertTrue(grid.focusTile("b"))
            assertSame(grid.tileComponents.getValue("b"), hub.page.focusTarget())
            triggerKey(grid.tileComponents.getValue("b"), KeyEvent.VK_DOWN)
            assertEquals(CANVAS_SESSIONS_TOOL, hub.toolsGrid.focusedId)

            triggerKey(hub.toolsGrid.tileComponents.getValue(CANVAS_SESSIONS_TOOL), KeyEvent.VK_UP)
            assertEquals("b", grid.focusedId)
        } finally {
            Disposer.dispose(hub)
        }
    }

    fun testCategoryScreenPreferredFocusAndBackToHubShortcuts() {
        val category =
            ReviewViewOption(
                CanvasTabKey.Charts,
                "Charts",
                "Chart views",
                subViews =
                    listOf(
                        ReviewViewOption(CanvasTabKey.ChartLines, "Lines", "Line chart"),
                        ReviewViewOption(CanvasTabKey.ChartCircles, "Circles", "Circle chart"),
                    ),
            )
        var backCalls = 0
        val screen =
            ReviewCategoryScreen(
                project = project,
                vocabulary = ReviewVocabulary.CODE,
                category = category,
                onOpenView = {},
                onBackToHub = { backCalls++ },
            )
        val manager = FileEditorManager.getInstance(project)
        try {
            screen.setSelected(CanvasTabKey.ChartCircles)
            screen.open(focus = false)
            val editor = manager.getEditors(screen.file).filterIsInstance<ReviewCanvasEditor>().single()
            assertSame(
                screen.tileGrid.tileComponents.getValue(viewTileId(CanvasTabKey.ChartCircles)),
                editor.preferredFocusedComponent,
            )

            triggerAncestorKey(screen.page, KeyEvent.VK_ESCAPE)
            triggerAncestorKey(screen.page, KeyEvent.VK_LEFT, InputEvent.ALT_DOWN_MASK)
            assertEquals(2, backCalls)
        } finally {
            Disposer.dispose(screen)
        }
    }

    fun testLauncherPrefersFocusOnThePickedSource() {
        val launcher = ReviewLauncher.getInstance(project)
        val start = startScreen(project, ReviewVocabulary.DIFF)
        val manager = FileEditorManager.getInstance(project)
        try {
            launcher.open(focus = false)
            val editor = manager.getEditors(launcher.file).filterIsInstance<ReviewCanvasEditor>().single()
            assertSame(launcher.sourceButtons.getValue("diff-one"), editor.preferredFocusedComponent)
            launcher.sourceButtons.getValue("diff-two").doClick()
            assertSame(launcher.sourceButtons.getValue("diff-two"), editor.preferredFocusedComponent)
        } finally {
            Disposer.dispose(start)
        }
    }

    private fun triggerKey(
        component: JComponent,
        keyCode: Int,
        modifiers: Int = 0,
    ) {
        val stroke = KeyStroke.getKeyStroke(keyCode, modifiers)
        val key = component.getInputMap(JComponent.WHEN_FOCUSED).get(stroke)
        assertNotNull("Expected key binding for $stroke", key)
        val action = component.actionMap.get(key)
        assertNotNull("Expected action for $key", action)
        action.actionPerformed(ActionEvent(component, ActionEvent.ACTION_PERFORMED, key.toString()))
    }

    private fun triggerAncestorKey(
        component: JComponent,
        keyCode: Int,
        modifiers: Int = 0,
    ) {
        val stroke = KeyStroke.getKeyStroke(keyCode, modifiers)
        val key = component.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(stroke)
        assertNotNull("Expected ancestor key binding for $stroke", key)
        val action = component.actionMap.get(key)
        assertNotNull("Expected action for $key", action)
        action.actionPerformed(ActionEvent(component, ActionEvent.ACTION_PERFORMED, key.toString()))
    }
}
