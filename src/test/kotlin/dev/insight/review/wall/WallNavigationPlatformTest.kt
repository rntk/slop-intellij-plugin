package dev.insight.review.wall

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import dev.insight.codereview.CodeFile
import dev.insight.codereview.CodeWallContent
import dev.insight.codereview.CodeWallView
import dev.insight.context.ContextSummaryActions
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.diff.DiffsWallContent
import dev.insight.diff.DiffsWallView
import dev.insight.diff.ReviewFile
import dev.insight.review.FileSummaries
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryKind
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JScrollPane
import javax.swing.KeyStroke

class WallNavigationPlatformTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            resetSavedWallModes()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testProjectWallRehighlightsOnApplicationColorChangesUntilDisposed() {
        var requests = 0
        val wall =
            WallView(
                DIFFS_WALL_LABELS,
                openLine = { _, _ -> },
                showAll = {},
                chats = null,
                highlighter =
                    WallHighlighter {
                        requests++
                        null
                    },
                openOnCanvas = null,
                onContext = null,
                summarize = null,
                cardWidthScale = 1.0,
                links = WallLinkSupport(project),
            )
        val owner = Disposer.newDisposable(testRootDisposable)
        Disposer.register(owner, wall)
        val block = WallBlock("A.kt", "A.kt", "", listOf(WallLine.source(1, "val a = 1")), 0)
        val publisher = ApplicationManager.getApplication().messageBus.syncPublisher(EditorColorsManager.TOPIC)
        val scheme = EditorColorsManager.getInstance().globalScheme

        wall.show(WallContent(WallScope(null, "All files"), listOf(block)))
        val blockView = wall.blocks.single()
        assertEquals(1, requests)
        publisher.globalSchemeChange(scheme)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(2, requests)

        publisher.globalSchemeChange(scheme)
        Disposer.dispose(owner)
        assertNull(blockView.parent)
        publisher.globalSchemeChange(scheme)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(2, requests)
    }

    fun testCodeWallViewRequestsAndShowsOnDemandSummary() {
        val requested = mutableListOf<String>()
        val files = listOf(CodeFile("src/A.kt", "/p/src/A.kt", "fun a() = 1\n"))
        val scope = WallScope(null, "All files")
        var available = false
        lateinit var wall: CodeWallView
        wall =
            CodeWallView(
                openFile = { _, _ -> },
                showAllFiles = {},
                project = project,
                summaryActions =
                    ContextSummaryActions(
                        available = { path, kind -> available && path == "src/A.kt" && kind == SummaryKind.FILE },
                        generate = { path, kind ->
                            assertEquals(SummaryKind.FILE, kind)
                            available = false
                            requested += path
                            wall.show(CodeWallContent(scope, files, FileSummaries(pending = setOf(path))))
                            true
                        },
                    ),
            )
        try {
            wall.show(CodeWallContent(scope, files))
            val pane = JScrollPane(wall.card)
            pane.setSize(1200, 800)
            relayout(pane)
            val surface =
                wall.view.blocks
                    .first()
                    .parent as JComponent
            assertTrue(
                wall.view.blocks
                    .first()
                    .active,
            )
            val toggle = surface.actionMap.get(surface.inputMap.get(KeyStroke.getKeyStroke("S")))!!
            assertFalse(toggle.isEnabled)
            press(surface, "S")
            assertTrue(requested.isEmpty())

            available = true
            assertTrue(toggle.isEnabled)
            press(surface, "S")
            assertEquals(listOf("src/A.kt"), requested)
            assertTrue(
                wall.view.blocks
                    .first()
                    .showsSummary,
            )
            assertTrue(toggle.isEnabled)

            wall.show(CodeWallContent(scope, files, FileSummaries(mapOf("src/A.kt" to "Returns 1."))))
            assertTrue(
                wall.view.blocks
                    .first()
                    .showsSummary,
            )
            press(surface, "S")
            press(surface, "S")
            assertTrue(
                wall.view.blocks
                    .first()
                    .showsSummary,
            )
            assertEquals(listOf("src/A.kt"), requested)
        } finally {
            Disposer.dispose(wall)
        }
    }

    fun testViewedToggleAndUnviewedFilterInCardsAndSkimModes() {
        fun descendants(root: Container): List<Component> =
            root.components.flatMap {
                listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList())
            }
        myFixture.addFileToProject("src/Extra.kt", "fun extra() = 1\n")
        val files =
            listOf("src/A.kt", "src/B.kt", "docs/C.md").map {
                ReviewFile(it, "/repo/$it", "old\n", "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val reviewed = ReviewedFiles().apply { restore(files) }
        val scope = WallScope(null, "All changes")
        val wall =
            DiffsWallView(
                { _, _ -> },
                {},
                project = project,
                review = WallReviewSupport(reviewed::isReviewed, { path, value -> reviewed.set(listOf(path), value) }),
            )
        val plainWall = DiffsWallView({ _, _ -> }, {}, project = project)
        try {
            plainWall.show(DiffsWallContent(scope, files))
            val plainPane =
                JScrollPane(plainWall.card).apply {
                    setSize(1200, 800)
                    relayout(this)
                }
            assertFalse(descendants(plainPane).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-unviewed" }.isVisible)
            assertFalse(descendants(plainPane).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-mark-all-viewed" }.isVisible)
            assertNull(
                plainWall.view.blocks
                    .first()
                    .viewedToggle,
            )
            assertTrue(
                plainWall.view.blocks.first().buildMenu().components.filterIsInstance<JMenuItem>().none {
                    it.text == "Mark Viewed" || it.text == "Mark Unviewed"
                },
            )

            wall.show(DiffsWallContent(scope, files))
            val pane =
                JScrollPane(wall.card).apply {
                    setSize(1200, 800)
                    relayout(this)
                }
            val surface =
                wall.view.blocks
                    .first()
                    .parent as JComponent
            val unviewedLink = descendants(pane).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-unviewed" }
            val markAllLink = descendants(pane).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-mark-all-viewed" }
            assertTrue(unviewedLink.isVisible)
            assertEquals("Only unviewed", unviewedLink.text)
            assertTrue(markAllLink.isVisible)
            assertEquals("Mark all viewed", markAllLink.text)

            val first = wall.view.blocks.first()
            val toggle = first.viewedToggle!!
            first.dispatchEvent(
                MouseEvent(
                    first,
                    MouseEvent.MOUSE_PRESSED,
                    0L,
                    InputEvent.BUTTON1_DOWN_MASK,
                    toggle.centerX.toInt(),
                    toggle.centerY.toInt(),
                    1,
                    false,
                    MouseEvent.BUTTON1,
                ),
            )
            assertTrue(reviewed.isReviewed("src/A.kt"))
            assertTrue(first.isViewed)

            // Menu item toggles viewed state back and forth.
            first
                .buildMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Mark Unviewed" }
                .doClick()
            assertFalse(reviewed.isReviewed("src/A.kt"))
            first
                .buildMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Mark Viewed" }
                .doClick()
            assertTrue(reviewed.isReviewed("src/A.kt"))

            // Added non-diff source cards cannot be marked viewed.
            wall.view.followLink(null, "src/Extra.kt", null, null)
            PlatformTestUtil.waitWithEventsDispatching("Extra.kt card", { wall.view.blocks.any { it.block.path == "src/Extra.kt" } }, 10)
            relayout(pane)
            val extra = wall.view.blocks.single { it.block.path == "src/Extra.kt" }
            assertNull(extra.viewedToggle)

            // Batch mark all viewed/unviewed ignores non-diff cards and updates link text.
            assertEquals("Mark all viewed", markAllLink.text)
            markAllLink.doClick()
            relayout(pane)
            assertTrue(files.all { reviewed.isReviewed(it.path) })
            assertFalse(reviewed.isReviewed("src/Extra.kt"))
            assertEquals("Mark all unviewed", markAllLink.text)
            markAllLink.doClick()
            relayout(pane)
            assertTrue(files.none { reviewed.isReviewed(it.path) })
            assertEquals("Mark all viewed", markAllLink.text)

            // Mark src/A.kt viewed again, then filter to unviewed files.
            wall.view.blocks
                .first()
                .buildMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Mark Viewed" }
                .doClick()
            assertTrue(reviewed.isReviewed("src/A.kt"))

            // Filtering hides viewed files and updates header link text.
            unviewedLink.doClick()
            relayout(pane)
            assertTrue(wall.view.showOnlyUnviewed)
            assertEquals("Show viewed", unviewedLink.text)
            assertEquals(listOf("src/B.kt", "docs/C.md", "src/Extra.kt"), wall.view.blocks.map { it.block.path })

            // Switch to Skim mode and mark the active file viewed with V: it disappears live.
            press(surface, "M")
            relayout(pane)
            assertEquals(WallMode.SKIM, wall.view.mode)
            wall.view.revealBlock(
                wall.view.blocks
                    .first()
                    .block.path,
                null,
            ) // the added Extra card was activated by following its link
            assertTrue(
                wall.view.blocks
                    .first()
                    .active,
            )
            press(surface, "V")
            relayout(pane)
            assertTrue(reviewed.isReviewed("src/B.kt"))
            assertEquals(listOf("docs/C.md", "src/Extra.kt"), wall.view.blocks.map { it.block.path })

            // Marking the last diff file viewed leaves only non-diff or empty message when no added cards exist.
            press(surface, "V")
            relayout(pane)
            assertTrue(reviewed.isReviewed("docs/C.md"))
            // Without Extra.kt, empty unviewed message is shown.
            wall.show(DiffsWallContent(WallScope(null, "Just diffs"), files))
            relayout(pane)
            assertTrue(wall.view.blocks.isEmpty())
            assertEquals("No unviewed files.", wall.view.emptyWallMessage())

            // Batch mark all unviewed/viewed while filtered restores and clears the wall live.
            assertEquals("Mark all unviewed", markAllLink.text)
            markAllLink.doClick()
            relayout(pane)
            assertTrue(files.none { reviewed.isReviewed(it.path) })
            assertEquals(files.map { it.path }, wall.view.blocks.map { it.block.path })
            assertEquals("Mark all viewed", markAllLink.text)
            markAllLink.doClick()
            relayout(pane)
            assertTrue(files.all { reviewed.isReviewed(it.path) })
            assertTrue(wall.view.blocks.isEmpty())
            assertEquals("Mark all unviewed", markAllLink.text)

            unviewedLink.doClick()
            relayout(pane)
            assertFalse(wall.view.showOnlyUnviewed)
            assertEquals("Only unviewed", unviewedLink.text)
            assertEquals(files.map { it.path }, wall.view.blocks.map { it.block.path })
        } finally {
            Disposer.dispose(plainWall)
            Disposer.dispose(wall)
        }
    }

    private fun relayout(component: Container) {
        component.doLayout()
        component.components.filterIsInstance<Container>().forEach(::relayout)
    }

    private fun press(
        surface: JComponent,
        stroke: String,
    ) = surface
        .getActionForKeyStroke(KeyStroke.getKeyStroke(stroke))!!
        .actionPerformed(ActionEvent(surface, 0, null))
}
