package dev.insight.review.ui

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention
import dev.insight.review.ReportLink
import dev.insight.review.ReportProjectIndex
import dev.insight.review.ReportTargetKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import java.awt.Point
import java.awt.datatransfer.DataFlavor
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

class LinkedTextFollowerTest : BasePlatformTestCase() {
    private val opened = mutableListOf<String>()
    private val urls = mutableListOf<String>()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var preferred: String? = null

    private val navigator =
        object : ContextualLinkedTextNavigator {
            override fun preferredFile(candidates: List<String>): String? = preferred

            override fun openFile(
                path: String,
                absolutePath: String?,
                lines: IntRange?,
                column: Int?,
            ) {
                opened += "$path $lines $column"
            }

            override fun openDeclaration(
                declaration: SymbolCandidate,
                mention: SymbolMention,
            ) = Unit

            override fun openUrl(url: String): Boolean {
                urls += url
                return true
            }
        }

    private fun follower() = LinkedTextFollower(project, scope, JPanel(), { navigator }, { ReportProjectIndex() })

    override fun tearDown() {
        try {
            scope.cancel()
        } finally {
            super.tearDown()
        }
    }

    private fun file(vararg paths: String) = ReportLink(0, "A.kt", ReportTargetKind.FILE, paths.toList(), 3..3, 7)

    private fun menu(
        link: ReportLink,
        hasSelection: Boolean = false,
    ): List<JMenuItem> =
        JPopupMenu()
            .also { follower().addMenuItems(it, link, Point(0, 0), hasSelection) }
            .components
            .filterIsInstance<JMenuItem>()

    private fun copied(item: JMenuItem): String? {
        item.doClick()
        return CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor)
    }

    fun testAFileLinkOpensItsOnlyCandidateOrThePreferredOneThroughTheView() {
        follower().activate(file("src/A.kt"), Point(0, 0), shift = false)
        preferred = "lib/A.kt"
        follower().activate(file("src/A.kt", "lib/A.kt"), Point(0, 0), shift = false)

        assertEquals(listOf("src/A.kt 3..3 7", "lib/A.kt 3..3 7"), opened)
    }

    fun testAnExternalLinkIsOfferedToTheViewAndHasOnlyAnOpenItem() {
        val link = ReportLink(0, "docs", ReportTargetKind.EXTERNAL_URL, externalUrl = "insight-card:1")

        follower().activate(link, Point(0, 0), shift = false)
        val items = menu(link)
        items.single().doClick()

        assertEquals("Open link", items.single().text)
        assertEquals(listOf("insight-card:1", "insight-card:1"), urls)
    }

    fun testFileAndDirectoryMenusCopyTheLinkedLocation() {
        val fileItems = menu(file("src/A.kt"), hasSelection = true)
        val directoryItems = menu(ReportLink(0, "src", ReportTargetKind.DIRECTORY, listOf("src/main")))

        assertEquals(listOf("Link context…", "Open in editor", "Copy path"), fileItems.map { it.text })
        assertEquals("src/A.kt:3:7", copied(fileItems.last()))
        assertEquals(listOf("Context…", "Copy path"), directoryItems.map { it.text })
        assertEquals("src/main/", copied(directoryItems.last()))
    }

    fun testASymbolMenuCopiesItsQualifiedName() {
        val link =
            ReportLink(0, "run()", ReportTargetKind.SYMBOL, symbol = SymbolMention(0, 5, "run", listOf("Task"), call = true))

        val items = menu(link)

        assertEquals(listOf("Context…", "Go to declaration", "Copy name"), items.map { it.text })
        assertEquals("Task.run", copied(items.last()))
    }
}
