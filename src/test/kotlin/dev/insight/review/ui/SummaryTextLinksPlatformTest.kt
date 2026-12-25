package dev.insight.review.ui

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.codereview.codeFile
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.SummaryTextLinkContext
import dev.insight.linkedtext.installSummaryTextLinks
import dev.insight.linkedtext.summaryEntryMenuItems
import dev.insight.linkedtext.summaryTextLinks
import dev.insight.linkedtext.summaryTextNavigator
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.Summary
import dev.insight.review.buildSummaryTree
import java.awt.Point
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

@Suppress("ktlint:standard:function-naming")
class SummaryTextLinksPlatformTest : BasePlatformTestCase() {
    fun `test Atoms file summary follows Markdown links on the canvas and resolves lines in the preview`() {
        val sourceText = "fun first() = 1\nfun second() = 2\n"
        val sourcePath = "src/A.kt"
        val targetPath = "src/B.kt"
        myFixture.addFileToProject(sourcePath, sourceText)
        val target = myFixture.addFileToProject(targetPath, sourceText).virtualFile
        val files = listOf(codeFile(sourcePath, sourceText), codeFile(targetPath, sourceText))
        val tree = buildSummaryTree(files)
        val node = tree.nodes.single { it.kind == SummaryKind.FILE && it.path == sourcePath }
        val summary = Summary.plain("See L2 and [the other file](src/B.kt#L2).")
        val content = AtomsContent(files, null, ReviewTopics(files), reviewSummaries = ReviewSummaries(tree, mapOf(node.id to summary)))
        val view =
            AtomsReadingState().apply {
                setFileTab(sourcePath, AtomFileTab.SUMMARY)
                previewTab = AtomPreviewTab.SUMMARY
                pinnedFile = sourcePath
            }
        val panel = AtomsPanel(content, view, AtomsPanelActions(), ReviewVocabulary.CODE, project)
        try {
            panel.animated = false
            panel.setSize(2400, 1200)
            panel.zoomTo(1.0, Point(0, 0))
            val index = panel.outline.files.indexOfFirst { it.path == sourcePath }
            val wall = panel.sectionView(index) as AtomWallBody
            val pane = checkNotNull(wall.summaryPane)
            val preview = checkNotNull(findDescendant<AtomSummaryPane>(checkNotNull(panel.shownNote())))
            PlatformTestUtil.waitWithEventsDispatching("Both summaries should resolve their links", {
                listOf(pane, preview).all { summaryPane ->
                    summaryPane.renderedLinks.any { it.primaryPath == sourcePath && it.lines == 2..2 } &&
                        summaryPane.renderedLinks.any { it.primaryPath == targetPath && it.lines == 2..2 }
                }
            }, 10)

            val renderedText = pane.document.getText(0, pane.document.length)
            assertFalse(renderedText.contains("src/B.kt"))
            val start = renderedText.indexOf("the other file")
            assertTrue(start >= 0)
            val glyph = pane.modelToView2D(start + 1)
            val pad = JBUI.scale(AtomWallBody.PAD)
            val x = checkNotNull(panel.sectionBounds(index)).x + 1 + pad + glyph.x
            val y = checkNotNull(panel.sectionBodyTop(index)) + pad + glyph.centerY
            val screen = panel.screenOf(Point2D.Double(x, y))
            for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED)) {
                panel.dispatchEvent(MouseEvent(panel, id, 0, 0, screen.x.toInt(), screen.y.toInt(), 1, false, MouseEvent.BUTTON1))
            }
            val editors = FileEditorManager.getInstance(project)
            PlatformTestUtil.waitWithEventsDispatching("The canvas link should open the referenced file", {
                target in editors.selectedFiles
            }, 10)
            assertEquals(
                1,
                editors.selectedTextEditor
                    ?.caretModel
                    ?.logicalPosition
                    ?.line,
            )
        } finally {
            panel.dispose()
        }
    }

    private fun summaryPane(text: String) = WrappedSummaryText(text, 400, JBFont.label(), emptyMap())

    private fun install(
        area: WrappedSummaryText,
        text: String,
        sourcePath: String? = null,
    ) {
        val navigator =
            summaryTextNavigator(
                project,
                sourcePath,
                listOfNotNull(sourcePath),
                listOf("src/A.kt", "src/B.kt"),
                isDiffReview = false,
            ) { _, _, _ -> null }
        installSummaryTextLinks(area, text, project, SummaryTextLinkContext(navigator))
        // Panes in a window follow the project's files; a headless pane needs its peer for that.
        JPanel().add(area)
        addTestPeer(area, testRootDisposable)
    }

    private fun waitForLinks(
        area: WrappedSummaryText,
        predicate: (List<dev.insight.linkedtext.LineLinkMatch>) -> Boolean,
    ) {
        PlatformTestUtil.waitWithEventsDispatching("Summary links should resolve", {
            summaryTextLinks(area)?.links?.invoke()?.let(predicate) == true
        }, 10)
    }

    fun `test summary text links files, lines and symbols without changing the text`() {
        myFixture.addFileToProject("src/A.kt", "fun alpha() = 1\nfun second() = 2\n")
        myFixture.addFileToProject("src/B.kt", "fun computeHelper(x: Int) = x + 1\n")
        val text = "The guard at L2 returns early, then calls `computeHelper` from src/B.kt."
        val area = summaryPane(text)
        install(area, text, sourcePath = "src/A.kt")
        waitForLinks(area) { links ->
            links.any { it.link.kind == ReportTargetKind.SYMBOL } && links.any { it.link.primaryPath == "src/B.kt" }
        }
        assertEquals(text, area.text)
        val links = summaryTextLinks(area)!!.links()
        assertEquals("computeHelper", text.substring(links.first { it.link.kind == ReportTargetKind.SYMBOL }.let { it.start until it.end }))
        val line = links.single { it.link.contextual }
        assertEquals("src/A.kt", line.link.primaryPath)
        assertEquals(2..2, line.link.lines)

        summaryTextLinks(area)!!.follow(links.first { it.link.primaryPath == "src/B.kt" && !it.link.contextual }, false)
        PlatformTestUtil.waitWithEventsDispatching("The linked file should open", {
            FileEditorManager.getInstance(project).selectedFiles.any { it.path.endsWith("src/B.kt") }
        }, 10)
    }

    fun `test linked summary menu lists the link's and the entry's items`() {
        myFixture.addFileToProject("src/B.kt", "fun beta() = 2\n")
        val text = "Moves the check into src/B.kt."
        val area = summaryPane(text)
        install(area, text)
        waitForLinks(area) { links -> links.any { it.link.primaryPath == "src/B.kt" } }
        installSummaryEntryMenu(area) { JPopupMenu().apply { add(JMenuItem("Open diff").apply { name = "entry" }) } }
        // The link's menu includes the entry's items, so the entry menu is not shown on its own.
        assertNull(area.componentPopupMenu)
        assertEquals(listOf("entry"), summaryEntryMenuItems(area)!!.components.map { it.name })

        area.caretPosition = text.indexOf("src/B.kt") + 2
        val menu = JPopupMenu()
        assertTrue(summaryTextLinks(area)!!.addItems(menu, null))
        val names = menu.components.mapNotNull { it.name }
        assertTrue(
            names.toString(),
            "text-link-action:Context" in names && "text-link-action:Open" in names && "text-link-action:CopyPath" in names,
        )

        area.select(0, text.length)
        val selectionMenu = JPopupMenu()
        summaryTextLinks(area)!!.addItems(selectionMenu, null)
        assertEquals("summary-selection-action:Context", selectionMenu.components.first().name)
    }
}
