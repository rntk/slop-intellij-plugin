package dev.insight.diff

import com.intellij.ui.components.ActionLink
import dev.insight.context.ContextSummaryActions
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummariesMode
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SourceChunk
import dev.insight.review.Summary
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.buildSummaryTree
import dev.insight.review.summarize
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.SegmentRef
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.SummaryLinks
import dev.insight.review.ui.SummaryMatch
import dev.insight.review.ui.SummaryTrace
import dev.insight.review.ui.SummaryWord
import dev.insight.review.ui.selectSummariesMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.text.JTextComponent

class SummaryExplorerTest {
    private fun file(path: String) = ReviewFile(path, "/repo/$path", null, "modified", "-old\n+new\n", "1")

    private val files get() = listOf("src/a.kt", "src/nested/b.kt", "src/nested/c.kt", "docs/readme.md").map(::file)

    @Test
    fun testPagesKeepSummariesAndNavigateWithSingleClicksBackAndBreadcrumbs() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })
        val opened = mutableListOf<String>()
        val canvas =
            NoteCanvas({ opened += it }, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.EXPLORER
            }

        fun named(name: String) = descendants(canvas).single { it.name == name }

        fun rows() = descendants(canvas).mapNotNull { it.name }.filter { it.startsWith("summary:") }

        fun clickRow(
            identity: String,
            button: Int = MouseEvent.BUTTON1,
        ) = click(named("summary:$identity"), button)

        fun back() = (named("summary-explorer-back") as JButton).doClick()
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            // The overview leads with the scope summary and lists its entries; a folder holding one file shows as that file.
            assertEquals(listOf("summary:directory:src", "summary:file:docs/readme.md"), rows())
            assertFalse((named("summary-explorer-back") as JButton).isEnabled)
            val lead = descendants(named("summary-page:root") as Container)
            assertTrue(lead.filterIsInstance<JTextComponent>().any { it.text == summaries.text(0) })
            clickRow("directory:src", MouseEvent.BUTTON3)
            assertEquals(listOf("summary:directory:src", "summary:file:docs/readme.md"), rows())
            clickRow("directory:src")
            assertEquals(listOf("summary:directory:src/nested", "summary:file:src/a.kt"), rows())
            clickRow("file:src/a.kt", MouseEvent.BUTTON2)
            assertTrue(opened.isEmpty())
            clickRow("file:src/a.kt")
            assertEquals(listOf("src/a.kt"), opened)
            assertEquals(listOf("root", "directory:src"), canvas.summariesView.explorerBreadcrumbs(tree).map { it.identity })
            clickRow("directory:src/nested")
            assertEquals(listOf("summary:file:src/nested/b.kt", "summary:file:src/nested/c.kt"), rows())

            // Streaming summaries and view switches retain the folder being read.
            canvas.updateSummaries(SummariesCard(summaries.summarize(mapOf(tree.nodes.last().id to "Updated summary.")), true, false))
            assertEquals(listOf("summary:file:src/nested/b.kt", "summary:file:src/nested/c.kt"), rows())
            for (mode in listOf("outline", "explorer")) selectSummariesMode(descendants(canvas), mode)
            assertEquals(listOf("summary:file:src/nested/b.kt", "summary:file:src/nested/c.kt"), rows())
            back()
            assertEquals(listOf("summary:directory:src/nested", "summary:file:src/a.kt"), rows())
            (named("summary-explorer-crumb:overview") as ActionLink).doClick()
            assertEquals(listOf("summary:directory:src", "summary:file:docs/readme.md"), rows())
            assertTrue(descendants(canvas).none { it.name == "summary-explorer-crumb:root" })
            assertFalse((named("summary-explorer-back") as JButton).isEnabled)
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testHierarchyFillsMissingFilesAndFoldersInTheOriginalSummary() {
        val tree = buildSummaryTree(files)
        val original = ReviewSummaries(tree)
        val file = tree.nodes.single { it.path == "src/a.kt" }
        val requested = mutableListOf<Pair<String, SummaryKind>>()
        val canvas =
            NoteCanvas(
                {},
                {},
                vocabulary = ReviewVocabulary.CODE,
                summaryActions =
                    SummaryCanvasActions(
                        contextSummaryActions =
                            ContextSummaryActions({ _, _ -> true }, { path, kind ->
                                requested += path to kind
                                true
                            }),
                    ),
            ).apply { setSize(1600, 900) }
        val hierarchy = SummariesCard(original, false, true, pages = setOf(CanvasTabKey.Hierarchy))

        fun link(identity: String) =
            descendants(canvas)
                .filterIsInstance<ActionLink>()
                .single { it.name == "summarize-entry:$identity" }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = hierarchy))
            link("file:src/a.kt").doClick()
            val folder = descendants(canvas).filterIsInstance<JComponent>().single { it.name == "node:directory:src" }
            folder.componentPopupMenu.components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Summarize" }
                .doClick()
            assertEquals(listOf("src/a.kt" to SummaryKind.FILE, "src" to SummaryKind.DIRECTORY), requested)

            canvas.updateSummaries(hierarchy.copy(summarySnapshot = hierarchy.summarySnapshot.copy(pendingIds = setOf(file.id))))
            val filling = link("file:src/a.kt")
            assertEquals("Summarizing…", filling.text)
            assertFalse(filling.isEnabled)
            assertTrue(link("file:src/nested/b.kt").isEnabled)

            canvas.updateSummaries(
                SummariesCard(original.summarize(mapOf(file.id to "Updates one file.")), false, true, pages = hierarchy.pages),
            )
            assertTrue(descendants(canvas).none { it.name == "summarize-entry:file:src/a.kt" })
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testScopedFolderResultAppearsOnItsCollapsedRootRow() {
        val tree = buildSummaryTree(files.filter { it.path.startsWith("src/nested/") })
        val original = ReviewSummaries(tree)
        val folder = tree.nodes.single { it.path == "src/nested" }
        val requested = mutableListOf<Pair<String, SummaryKind>>()
        val canvas =
            NoteCanvas(
                {},
                {},
                summaryActions =
                    SummaryCanvasActions(
                        contextSummaryActions =
                            ContextSummaryActions({ _, _ -> true }, { path, kind ->
                                requested += path to kind
                                true
                            }),
                    ),
            ).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.HIERARCHY
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(original, false, true)))
            val link = descendants(canvas).filterIsInstance<ActionLink>().single { it.name == "summarize-entry:root" }
            link.doClick()
            assertEquals(listOf("src/nested" to SummaryKind.DIRECTORY), requested)

            val prose = "Two helpers validate input."
            val childSummary = Summary(listOf(SummarySegment("Validates input.", listOf(SummarySource.Rows(1, 1)))))
            val folderSummary = Summary(listOf(SummarySegment(prose, listOf(SummarySource.Claim(0, 0)))))
            val stored =
                original.summarize(
                    folder.children.associateWith { childSummary } + (folder.id to folderSummary),
                    reuseSingleChildren = false,
                )
            assertNull(stored.text(tree.root.id))
            canvas.summariesView.toggle(tree.root.identity)
            val card = SummariesCard(stored, false, true)
            canvas.updateSummaries(card)
            val root = descendants(canvas).filterIsInstance<JTextComponent>().single { it.name == "summary:root" }
            assertEquals(prose, root.text)
            assertTrue(descendants(canvas).none { it.name == "summarize-entry:root" })
            assertTrue(descendants(canvas).filterIsInstance<JButton>().single { it.text == "Continue" }.isEnabled)

            val links = SummaryLinks(card.reading)
            assertTrue(SegmentRef(folder.children.first(), 0) in links.descendants(listOf(SegmentRef(tree.root.id, 0))))
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testFiltersAndSearchResultsChooseAPage() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })
        val state =
            ChangeSummariesViewState().apply {
                mode = ReviewSummariesMode.EXPLORER
                update(tree)
            }
        val nested = tree.nodes.single { it.identity == "directory:src/nested" }
        val target = tree.nodes.single { it.path == "src/nested/b.kt" }

        fun visible() = state.explorerEntries(summaries).map { it.identity }.toSet()
        assertEquals(setOf("directory:docs", "directory:src"), visible())
        state.browse(nested.identity, tree)
        assertEquals(setOf("file:src/nested/b.kt", "file:src/nested/c.kt"), visible())
        val fork = state.fork()
        fork.explorerBack()
        assertEquals(nested.identity, state.explorerBreadcrumbs(tree).last().identity)
        assertEquals("directory:src", fork.explorerBreadcrumbs(tree).last().identity)

        state.fuzzy = "readme"
        state.updateExplorer(summaries)
        assertTrue(state.explorerBreadcrumbs(tree).isEmpty())
        assertEquals(listOf("directory:docs"), state.explorerEntries(summaries).map { it.identity })
        state.fuzzy = "no-such-summary"
        state.updateExplorer(summaries)
        assertTrue(state.explorerEntries(summaries).isEmpty())
        state.clearSearch()

        val rootText = summaries.text(0)!!
        val word = SummaryWord.split(rootText).first()
        val trace =
            SummaryTrace(
                "root",
                rootText,
                word,
                listOf(word),
                "nested",
                listOf(SummaryMatch(target.id, target.identity, true, tree.depth(target.id))),
            )
        state.showTrace(tree, trace)
        assertEquals(nested.identity, state.explorerBreadcrumbs(tree).last().identity)
        assertEquals(target.identity, state.selected)
        assertTrue(target.identity in state.explorerEntries(summaries).map { it.identity })
        val search = state.fork()
        search.showTrace(tree, trace)
        search.updateExplorer(summaries)
        assertEquals(listOf(target.identity), search.explorerEntries(summaries).map { it.identity })
    }

    @Test
    fun testRemovedFoldersReturnToSurvivingAncestorAndEmptyScopesHaveNoRows() {
        val tree = buildSummaryTree(files)
        val state =
            ChangeSummariesViewState().apply {
                update(tree)
                browse("directory:src/nested", tree)
            }
        val changed = buildSummaryTree(listOf(file("src/a.kt"), file("src/d.kt"), file("docs/readme.md")))
        state.update(changed)
        assertEquals("directory:src", state.explorerBreadcrumbs(changed).last().identity)
        assertEquals(listOf("file:src/a.kt", "file:src/d.kt"), state.explorerEntries(ReviewSummaries(changed)).map { it.identity })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.EXPLORER
            }
        try {
            canvas.showNotes(
                CanvasState(emptyList(), summaries = SummariesCard(ReviewSummaries(buildSummaryTree(emptyList())), false, false)),
            )
            assertTrue(descendants(canvas).none { it.name?.startsWith("summary:") == true })
            assertFalse((descendants(canvas).single { it.name == "summary-explorer-back" } as JButton).isEnabled)
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testChunkedFilesOpenTheirSourceAndHaveNoPartPages() {
        val tree =
            buildSummaryTree(listOf(file("big.kt")), chunks = {
                listOf(SourceChunk(0, 1..10, "first"), SourceChunk(1, 11..20, "second"))
            })
        val opened = mutableListOf<SummaryNode>()
        val canvas =
            NoteCanvas({}, {}, vocabulary = ReviewVocabulary.CODE, summaryActions = SummaryCanvasActions(openNode = { opened += it }))
                .apply {
                    setSize(1600, 900)
                    summariesView.mode = ReviewSummariesMode.EXPLORER
                    summariesView.browse("root", tree)
                }

        fun named(name: String) = descendants(canvas).single { it.name == name }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(ReviewSummaries(tree), false, false)))
            click(named("summary:file:big.kt"))
            assertEquals(SummaryKind.FILE, opened.single().kind)
            assertTrue(descendants(canvas).filterIsInstance<ActionLink>().none { it.text == "Browse parts" })
            assertTrue(descendants(canvas).none { it.name?.contains("chunk") == true })
            // Browsing into a part's identity lands on the file that holds it.
            canvas.summariesView.browse("chunk:big.kt:1", tree)
            assertEquals(
                "file:big.kt",
                canvas.summariesView
                    .explorerBreadcrumbs(tree)
                    .last()
                    .identity,
            )
        } finally {
            canvas.dispose()
        }
    }

    private fun click(
        component: Component,
        button: Int = MouseEvent.BUTTON1,
    ) {
        component.dispatchEvent(MouseEvent(component, MouseEvent.MOUSE_CLICKED, 0, 0, 5, 5, 1, false, button))
    }

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap {
            listOf(it) + if (it is Container) descendants(it) else emptyList()
        }
}
