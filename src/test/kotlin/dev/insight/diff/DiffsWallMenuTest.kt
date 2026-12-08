package dev.insight.diff

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummariesMode
import dev.insight.review.ReviewTopics
import dev.insight.review.buildSummaryTree
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChangeTopicsMode
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.TopicsCard
import java.awt.Component
import java.awt.Container
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

/** Every view of the summaries and topics cards offers "Open on diffs wall" for entries that hold several files. */
class DiffsWallMenuTest : BasePlatformTestCase() {
    private val label = "Open on diffs wall"
    private val files =
        listOf("src/a.kt", "src/nested/b.kt", "docs/c.kt", "docs/d.kt").map {
            ReviewFile(it, "/repo/$it", null, "modified", "-old\n+new\n", "1")
        }
    private val tree = buildSummaryTree(files)
    private val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })

    private fun descendants(root: Container): List<Component> =
        root.components.flatMap {
            listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList())
        }

    private fun layoutTree(component: Container) {
        component.doLayout()
        component.components.filterIsInstance<Container>().forEach(::layoutTree)
    }

    private fun wallItems(canvas: NoteCanvas): List<JMenuItem> =
        descendants(canvas)
            .filterIsInstance<JComponent>()
            .mapNotNull { it.componentPopupMenu }
            .plus(
                dev.insight.review.ui
                    .documentEntryMenus(canvas),
            ).distinct()
            .flatMap(::wallItems)

    private fun wallItems(popup: JPopupMenu) = popup.components.filterIsInstance<JMenuItem>().filter { it.text == label }

    private fun summariesCanvas(
        mode: ReviewSummariesMode,
        wall: ((List<ReviewSource>, String) -> Unit)?,
    ) = NoteCanvas({}, {}, project = project, summaryActions = SummaryCanvasActions(openOnWall = wall)).apply {
        setSize(1600, 900)
        summariesView.mode = mode
        showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
        layoutTree(this)
    }

    fun testEverySummariesViewOffersTheWallForFolders() {
        for (mode in listOf(
            ReviewSummariesMode.OUTLINE,
            ReviewSummariesMode.HIERARCHY,
            ReviewSummariesMode.DOCUMENT,
            ReviewSummariesMode.SPLIT,
            ReviewSummariesMode.TREE,
        )) {
            val opened = mutableListOf<Pair<Set<String>, String>>()
            val canvas = summariesCanvas(mode) { files, title -> opened += files.map { it.path }.toSet() to title }
            try {
                val items = wallItems(canvas)
                assertTrue("$mode offers the wall", items.isNotEmpty())
                items.forEach { it.doClick() }
                assertEquals("$mode: ${opened.map { it.second }}", items.size, opened.size)
                val src = opened.firstOrNull { it.second == "src" }
                assertEquals("$mode: ${opened.map { it.second }}", setOf("src/a.kt", "src/nested/b.kt"), src?.first)
                assertTrue("$mode keeps the whole change as a title", opened.any { it.first.size == files.size })
            } finally {
                canvas.dispose()
            }
        }
    }

    fun testWallIsAbsentWithoutTheCallback() {
        for (mode in listOf(
            ReviewSummariesMode.OUTLINE,
            ReviewSummariesMode.HIERARCHY,
            ReviewSummariesMode.DOCUMENT,
            ReviewSummariesMode.SPLIT,
            ReviewSummariesMode.TREE,
        )) {
            val canvas = summariesCanvas(mode, null)
            try {
                assertTrue(mode.toString(), wallItems(canvas).isEmpty())
            } finally {
                canvas.dispose()
            }
        }
    }

    private fun topicsCanvas(
        mode: ChangeTopicsMode,
        wall: ((List<ReviewSource>, String) -> Unit)?,
        topics: ReviewTopics,
    ) = NoteCanvas({}, {}, summaryActions = SummaryCanvasActions(openOnWall = wall)).apply {
        setSize(1600, 900)
        topicsView.mode = mode
        showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, summaries, canRun = false)))
        layoutTree(this)
    }

    fun testTopicsOfBothModesOpenOnTheWall() {
        val topics =
            ReviewTopics(
                files,
                mapOf(
                    "src/a.kt" to "Storage > Wallet",
                    "src/nested/b.kt" to "Storage > Wallet",
                    "docs/c.kt" to "UI",
                    "docs/d.kt" to "UI",
                ),
            )
        for (mode in ChangeTopicsMode.entries.filter { it != ChangeTopicsMode.RADAR }) { // The radar has no topic entries.
            val opened = mutableListOf<Pair<Set<String>, String>>()
            val canvas = topicsCanvas(mode, { files, title -> opened += files.map { it.path }.toSet() to title }, topics)
            try {
                // The tree names its entries by their reading identity: "topic:storage > wallet".
                fun menu(name: String): JPopupMenu =
                    if (mode == ChangeTopicsMode.DOCUMENT) {
                        dev.insight.review.ui
                            .documentEntryMenu(canvas, name.removePrefix("topic:"))!!
                    } else {
                        val entryName =
                            if (mode == ChangeTopicsMode.TREE) {
                                "summary-tree:topic-tree/topic:" + name.substringAfter(':').substringAfter(':')
                            } else {
                                name
                            }
                        (descendants(canvas).first { it.name == entryName } as JComponent).componentPopupMenu
                    }
                wallItems(menu("topic:0:storage")).single().doClick()
                wallItems(menu("topic:1:storage > wallet")).single().doClick()
                wallItems(menu("topic:0:ui")).single().doClick()
                assertEquals(
                    mode.toString(),
                    listOf(
                        setOf("src/a.kt", "src/nested/b.kt"),
                        setOf("src/a.kt", "src/nested/b.kt"),
                        setOf("docs/c.kt", "docs/d.kt"),
                    ),
                    opened.map { it.first },
                )
                assertEquals(mode.toString(), listOf("Storage", "Storage > Wallet", "UI"), opened.map { it.second })
            } finally {
                canvas.dispose()
            }
        }
    }

    fun testTopicsHaveNoWallWithoutTheCallback() {
        val topics = ReviewTopics(files, files.associate { it.path to "Storage" })
        for (mode in ChangeTopicsMode.entries) {
            val canvas = topicsCanvas(mode, null, topics)
            try {
                assertTrue(mode.toString(), wallItems(canvas).isEmpty())
            } finally {
                canvas.dispose()
            }
        }
    }
}
