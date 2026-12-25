package dev.insight.linkedtext

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBTextArea
import dev.insight.review.ui.addTestPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

/** Linked text hands its Context picker requests to the project's [LinkedTextActions]. */
class LinkedTextActionsTest : BasePlatformTestCase() {
    private class LinkRequest(
        val link: ReportLink,
        val path: String,
        val owner: JComponent,
        val captured: (() -> LinkContextPick?)?,
    )

    private class SelectionRequest(
        val selection: LinkedTextSelection,
        val owner: JComponent,
        val captured: (() -> LinkContextPick)?,
    )

    private val links = mutableListOf<LinkRequest>()
    private val selections = mutableListOf<SelectionRequest>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val reviewPick = object : LinkContextPick {}

    override fun setUp() {
        super.setUp()
        val recording =
            object : LinkedTextActions {
                override fun showLinkContext(
                    link: ReportLink,
                    path: String,
                    absolutePath: String?,
                    owner: JComponent,
                    at: RelativePoint,
                    captured: (() -> LinkContextPick?)?,
                ) {
                    links += LinkRequest(link, path, owner, captured)
                }

                override fun showSelectionContext(
                    selection: LinkedTextSelection,
                    owner: JComponent,
                    at: RelativePoint,
                    captured: (() -> LinkContextPick)?,
                ) {
                    selections += SelectionRequest(selection, owner, captured)
                }
            }
        project.replaceService(LinkedTextActions::class.java, recording, testRootDisposable)
    }

    override fun tearDown() {
        try {
            scope.cancel()
        } finally {
            super.tearDown()
        }
    }

    private fun contextItem(menu: JPopupMenu) = menu.components.filterIsInstance<JMenuItem>().first()

    private fun pane(): LinkedTextPane {
        myFixture.addFileToProject("src/A.kt", "fun a() = 1\n")
        return LinkedTextPane(project, scope).apply {
            setSize(400, 100)
            markdown = "`src/A.kt:1` first"
            addTestPeer(this, testRootDisposable)
            PlatformTestUtil.waitWithEventsDispatching("links should resolve", { renderedLinks.isNotEmpty() }, 10)
        }
    }

    private fun navigator(captured: () -> LinkContextPick?) =
        summaryTextNavigator(project, null, emptyList(), emptyList(), isDiffReview = false) { _, _, _ -> captured }

    fun testAPaneBuiltWithoutAnyWiringOffersItsSelectionAndLinksToTheActions() {
        val pane = pane()
        pane.selectAll()
        contextItem(pane.contextMenu(Point(399, 99))!!).doClick()

        val request = selections.single()
        assertSame(pane, request.owner)
        assertEquals("Selected text", request.selection.label)
        assertTrue(
            request.selection.selection.text
                .contains("first"),
        )
        assertEquals(listOf("src/A.kt"), request.selection.links.map { it.primaryPath })
        assertNotNull(request.selection.absolutePath("src/A.kt"))
        assertNull(request.captured)

        pane.activateLink(pane.renderedLinks.single(), shift = true)
        assertEquals("src/A.kt", links.single().path)
        assertEquals(1..1, links.single().link.lines)
        assertNull(links.single().captured)
    }

    fun testALinkCarriesWhatTheViewsNavigatorCaptured() {
        val owner = JPanel()
        val follower = LinkedTextFollower(project, scope, owner, { navigator { reviewPick } }, { ReportProjectIndex() })
        follower.showContext(ReportLink(0, "src", ReportTargetKind.DIRECTORY, listOf("src")), Point(0, 0))

        val request = links.single()
        assertSame(owner, request.owner)
        assertEquals("src", request.path)
        assertSame(reviewPick, request.captured!!())
    }

    fun testASummarysSelectionCarriesWhatItsViewCaptured() {
        val captured = mutableListOf<LinkedTextSelection>()

        fun select(context: SummaryTextLinkContext) {
            val area = JBTextArea("Plain words")
            installSummaryTextLinks(area, area.text, project, context)
            area.selectAll()
            contextItem(JPopupMenu().also { summaryTextLinks(area)!!.addItems(it, Point(0, 0)) }).doClick()
        }
        select(SummaryTextLinkContext(navigator { null }))
        select(
            SummaryTextLinkContext(navigator { null }, { selection ->
                captured += selection
                { reviewPick }
            }),
        )

        assertEquals(listOf("Selected summary text", "Selected summary text"), selections.map { it.selection.label })
        assertEquals(listOf("Plain words", "Plain words"), selections.map { it.selection.selection.text })
        assertNull(selections.first().captured)
        assertSame(selections.last().selection, captured.single())
        assertSame(reviewPick, selections.last().captured!!())
    }
}
