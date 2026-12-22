package dev.insight.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.awt.RelativePoint
import dev.insight.codereview.CodeFile
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.diff.ReviewFile
import java.awt.Point
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

class SourceTitleContextTest : BasePlatformTestCase() {
    private val text = "package sample\n\nfun greet(): String {\n    return \"hi\"\n}\n"
    private val file = CodeFile("src/Greet.kt", "/repo/src/Greet.kt", text, "c1")

    fun testADeclarationTitleSelectsTheDeclarationsLinesFirst() {
        val pick = sourceRangeContextPick(project, file, 3..5)!!
        val first = pick.candidates.first()
        assertEquals(ContextScopeKind.SELECTION, first.kind)
        assertEquals(3..5, first.lines)
        assertEquals("src/Greet.kt", first.path)
        assertTrue(pick.candidates.any { it.kind == ContextScopeKind.FILE })
    }

    fun testAFileTitleOffersTheWholeFileWithoutASelection() {
        val pick = sourceRangeContextPick(project, file, null)!!
        assertTrue(pick.candidates.none { it.kind == ContextScopeKind.SELECTION })
        assertTrue(pick.candidates.any { it.kind == ContextScopeKind.FILE })
    }

    fun testTheCaretLineCanDifferFromTheFirstSelectedLine() {
        val pick = sourceRangeContextPick(project, file, 3..5, line = 4)!!
        assertTrue(pick.candidates.any { it.kind == ContextScopeKind.LINE && it.lines == 4..4 })
    }

    fun testTheReviewsCallbacksTravelWithThePick() {
        var opened: IntRange? = null
        val host = AtomsContextHost(openOnCanvas = { opened = it.lines }, reviewDestinations = { emptyMap() })
        val pick = sourceRangeContextPick(project, file, 3..5, host)!!
        pick.data[ContextKeys.OPEN_ON_CANVAS]!!.invoke(pick.candidates.first())
        assertEquals(3..5, opened)
        assertNull(sourceRangeContextPick(project, file, 3..5)!!.data[ContextKeys.OPEN_ON_CANVAS])
    }

    fun testADiffTitlePicksTheChangedFile() {
        val diff =
            ReviewFile(
                "src/A.kt",
                "/repo/src/A.kt",
                null,
                "modified",
                "@@ -1,2 +1,2 @@\n a\n-b\n+c\n",
                "a1",
                "a\nb\n",
                "a\nc\n",
            )
        val pick = sourceRangeContextPick(project, diff, 2..2)!!
        assertTrue(pick.candidates.isNotEmpty())
        assertEquals(diff, pick.data[ContextKeys.REVIEW_FILE])
    }

    fun testATitleMenuLeadsWithContextAndNeedsAProject() {
        assertNull(sourceContextMenu(null, file))
        val menu = sourceContextMenu(project, file, 3..5)!!()
        val item = menu.components.single() as JMenuItem
        assertEquals("Context…", item.text)
        assertEquals("summary-action:Context", item.name)
    }

    fun testATitleMenuIsSharedByTheTitleAndWhatItHoldsAndBuiltOnce() {
        var builds = 0
        val title = JPanel().apply { add(JLabel("Greet.kt")) }
        title.installTitleMenu {
            builds++
            JPopupMenu().apply { add(JMenuItem("Context…")) }
        }
        assertEquals(0, builds)
        val label = title.getComponent(0) as JLabel
        assertSame(title.componentPopupMenu, label.componentPopupMenu)
        assertEquals(1, title.componentPopupMenu.componentCount)
        assertEquals(1, builds)
    }

    fun testAMenuPicksItsContextItemAndAnchorsItWhereThePointerWas() {
        val menu = JPopupMenu()
        assertFalse(menu.pickContext(JPanel(), RelativePoint(JPanel(), Point(1, 2))))
        addReviewContextItem(menu, project) { null }
        menu.anchorContextItems(RelativePoint(JPanel(), Point(3, 4)))
        val owner = JPanel()
        assertTrue(menu.pickContext(owner, RelativePoint(owner, Point(5, 6))))
    }
}
