package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.CodeFile
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.buildSummaryTree
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.MouseEvent
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke

class HierarchyPreviewTest : BasePlatformTestCase() {
    private val files get() =
        listOf("src/a.kt", "src/b.kt", "docs/readme.md").map {
            ReviewFile(it, "/repo/$it", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
        }

    fun testHierarchyPreviewsAreOptInAndCanBeHiddenAcrossRefreshes() {
        for (vocabulary in listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE)) {
            for (topics in listOf(false, true)) {
                val files =
                    if (vocabulary == ReviewVocabulary.DIFF) {
                        files
                    } else {
                        listOf(CodeFile("src/a.kt", "/repo/src/a.kt", "val answer = 42\n"))
                    }
                val summaries = ReviewSummaries(buildSummaryTree(files))
                val state =
                    if (topics) {
                        CanvasState(
                            emptyList(),
                            topics =
                                TopicsCard(
                                    ReviewTopics(files).assign(files.first().path, "Product>Storage"),
                                    summaries,
                                    canRun = true,
                                ),
                        )
                    } else {
                        CanvasState(
                            emptyList(),
                            summaries = SummariesCard(summaries, false, true, pages = setOf(dev.insight.review.CanvasTabKey.Hierarchy)),
                        )
                    }
                val canvas = NoteCanvas({}, {}, vocabulary = vocabulary).apply { setSize(1600, 900) }
                val checkboxName = if (topics) "topics-show-diffs" else "summaries-show-diffs"

                fun checkbox() = descendants(canvas).filterIsInstance<JCheckBox>().single { it.name == checkboxName }

                fun previews() = descendants(canvas).filterIsInstance<HierarchyPreviewPanel>()
                try {
                    canvas.showNotes(state)
                    if (topics) selectTopicsMode(descendants(canvas), "Hierarchy")
                    assertFalse(checkbox().isSelected)
                    assertTrue(previews().isEmpty())
                    checkbox().doClick()
                    assertTrue(checkbox().isSelected)
                    previews().single().showFiles(files.take(1))
                    canvas.showNotes(state)
                    assertTrue(checkbox().isSelected)
                    val preview = previews().single()
                    val editor =
                        descendants(preview).filterIsInstance<Disposable>().single {
                            it is DiffFileEditor || it is DiffSourceEditor
                        }
                    checkbox().doClick()
                    assertTrue(if (editor is DiffFileEditor) editor.isDisposed else (editor as DiffSourceEditor).editor.isDisposed)
                    assertFalse(checkbox().isSelected)
                    assertTrue(previews().isEmpty())
                    canvas.showNotes(state)
                    assertTrue(previews().isEmpty())
                    checkbox().doClick()
                    assertEquals(1, previews().size)
                    assertEquals(1, descendants(previews().single()).count { it.name == "hierarchy-preview:${files.first().path}" })
                } finally {
                    canvas.dispose()
                }
            }
        }
    }

    fun testNativeDiffAndSourceViewersAreDisposedWhenScopeChanges() {
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val chart =
            ChangeSummaryHierarchyPanel(
                SummariesCard(summaries, false, true),
                ChangeSummariesViewState(),
                1000,
                1.0,
                ChangeSummaryActions({}, {}, {}, {}),
            )
        val preview = HierarchyPreviewPanel(chart, JPanel(), project)
        try {
            preview.showFiles(files.take(1))
            val diff = descendants(preview).filterIsInstance<DiffFileEditor>().single()
            preview.showFiles(listOf(CodeFile("src/c.kt", "/repo/src/c.kt", "val captured = 1\n")))
            assertTrue(diff.isDisposed)
            val source = descendants(preview).filterIsInstance<DiffSourceEditor>().single()
            assertEquals("val captured = 1\n", source.editor.document.text)
            preview.showFiles(emptyList())
            assertTrue(source.editor.isDisposed)
        } finally {
            Disposer.dispose(preview)
        }
    }

    fun testSummaryHoverAndClickFollowScopeAndReleasePreviousViewers() {
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val chart =
            ChangeSummaryHierarchyPanel(
                SummariesCard(summaries, false, true),
                ChangeSummariesViewState(),
                1000,
                1.0,
                ChangeSummaryActions({}, {}, {}, {}),
            )
        exercise(chart, "node:root", "node:directory:src", "summary:file:src/a.kt")
    }

    fun testHoverWaitsCapsFilesAndKeepsSharedViewers() {
        val many =
            (1..10).map {
                ReviewFile("src/f$it.kt", "/repo/src/f$it.kt", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val summaries = ReviewSummaries(buildSummaryTree(many))
        val chart =
            ChangeSummaryHierarchyPanel(
                SummariesCard(summaries, false, true),
                ChangeSummariesViewState(),
                1000,
                1.0,
                ChangeSummaryActions({}, {}, {}, {}),
            )
        var created = 0
        val released = mutableListOf<String>()
        val preview =
            HierarchyPreviewPanel(chart, JPanel(), project, createViewer = { file ->
                created++
                object : JPanel(), Disposable {
                    override fun dispose() {
                        released += file.path
                    }
                }
            })

        fun shown() =
            descendants(preview)
                .mapNotNull { it.name?.takeIf { name -> name.startsWith("hierarchy-preview:") } }
                .map { it.removePrefix("hierarchy-preview:") }
        try {
            val root = chart.components.single { it.name == "node:root" }
            root.dispatchEvent(MouseEvent(root, MouseEvent.MOUSE_ENTERED, 0, 0, 2, 2, 0, false))
            assertTrue("Hover waits before building viewers", shown().isEmpty())
            assertEquals(0, created)
            preview.flushHover()
            assertEquals(HierarchyPreviewPanel.MAX_FILES, shown().size)
            assertEquals(HierarchyPreviewPanel.MAX_FILES, created)
            assertEquals(1, descendants(preview).count { it.name == "hierarchy-preview-more" })

            val kept = shown().take(2)
            preview.showFiles(many.filter { it.path in kept })
            assertEquals(kept, shown())
            assertEquals("Shared files keep their viewers", HierarchyPreviewPanel.MAX_FILES, created)
            assertEquals(HierarchyPreviewPanel.MAX_FILES - 2, released.size)
            assertTrue(released.none { it in kept })
            assertTrue(descendants(preview).none { it.name == "hierarchy-preview-more" })
        } finally {
            Disposer.dispose(preview)
        }
        assertEquals(HierarchyPreviewPanel.MAX_FILES, released.size)
    }

    fun testHoverCancelsWhenPointerLeavesScope() {
        val many =
            (1..10).map {
                ReviewFile("src/f$it.kt", "/repo/src/f$it.kt", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val summaries = ReviewSummaries(buildSummaryTree(many))
        val chart =
            ChangeSummaryHierarchyPanel(
                SummariesCard(summaries, false, true),
                ChangeSummariesViewState(),
                1000,
                1.0,
                ChangeSummaryActions({}, {}, {}, {}),
            ).apply {
                setSize(1000, 600)
                doLayout()
            }
        var created = 0
        val preview =
            HierarchyPreviewPanel(chart, JPanel(), project, createViewer = {
                created++
                JPanel()
            })

        fun shown() =
            descendants(preview)
                .mapNotNull { it.name?.takeIf { name -> name.startsWith("hierarchy-preview:") } }
                .map { it.removePrefix("hierarchy-preview:") }
        try {
            val root = chart.components.single { it.name == "node:root" }
            assertTrue("Expected root node to be laid out", root.width > 2 && root.height > 2)

            root.dispatchEvent(MouseEvent(root, MouseEvent.MOUSE_ENTERED, 0, 0, 2, 2, 0, false))
            root.dispatchEvent(MouseEvent(root, MouseEvent.MOUSE_EXITED, 0, 0, -1, -1, 0, false))
            preview.flushHover()
            assertTrue("Exiting scope should cancel pending hover", shown().isEmpty())
            assertEquals(0, created)

            root.dispatchEvent(MouseEvent(root, MouseEvent.MOUSE_ENTERED, 0, 0, 2, 2, 0, false))
            root.dispatchEvent(MouseEvent(root, MouseEvent.MOUSE_EXITED, 0, 0, 2, 2, 0, false))
            preview.flushHover()
            assertEquals(HierarchyPreviewPanel.MAX_FILES, shown().size)
            assertEquals(HierarchyPreviewPanel.MAX_FILES, created)
        } finally {
            Disposer.dispose(preview)
        }
    }

    fun testTopicsAndFoldedSummaryUseOnlyTheirDescendantFiles() {
        val files = files
        val topics =
            ReviewTopics(files)
                .assign(files[0].path, "Product>Storage")
                .assign(files[1].path, "Product>Storage")
                .assign(files[2].path, "Docs>Guide")
        val card = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), canRun = true)
        val state = ChangeTopicsViewState()
        state.selectLevel(0, state.fullOutline(card))
        val chart = ChangeTopicHierarchyPanel(card, state, 1000, 1.0, ChangeTopicActions({}, {}))
        exercise(chart, "topic:0:product", "summary:0:product", "topic:0:docs", listOf("docs/readme.md"))
    }

    fun testHierarchyKeysFoldBranchesAndOpenFiles() {
        val files = files
        val path = files.first().path
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val summaryCard = SummariesCard(summaries, false, true)
        val summaryState =
            ChangeSummariesViewState().apply {
                update(tree)
                toggle("root")
            }
        var opened: String? = null

        fun summaryPanel() =
            ChangeSummaryHierarchyPanel(
                summaryCard,
                summaryState,
                1000,
                1.0,
                ChangeSummaryActions(summaryState::toggle, {}, {}, null, openNode = { opened = it.path }),
            )

        press(summaryPanel().anchors.getValue("root"), "RIGHT")
        press(summaryPanel().anchors.getValue("file:$path"), "ENTER")
        assertEquals(path, opened)
        press(summaryPanel().anchors.getValue("root"), "LEFT")
        assertEquals(setOf("root"), summaryPanel().anchors.keys)
        press(summaryPanel().anchors.getValue("root"), "ENTER")
        assertTrue(summaryPanel().anchors.size > 1)

        val topics = ReviewTopics(files).assign(path, "Product>Storage")
        val topicCard = TopicsCard(topics, summaries, canRun = true)
        val topicState = ChangeTopicsViewState()

        fun topicPanel() =
            ChangeTopicHierarchyPanel(
                topicCard,
                topicState,
                1000,
                1.0,
                ChangeTopicActions({}, null, openNode = { opened = it.path }),
            )

        opened = null
        press(topicPanel().anchors.getValue("topic:product"), "ENTER")
        assertFalse(topicPanel().anchors.containsKey("file:$path"))
        press(topicPanel().anchors.getValue("topic:product"), "RIGHT")
        press(topicPanel().anchors.getValue("file:$path"), "ENTER")
        assertEquals(path, opened)
    }

    private fun press(
        card: JComponent,
        key: String,
    ) {
        assertTrue(card.isFocusable)
        val action = card.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(key))
        assertNotNull(action)
        card.actionMap.get(action).actionPerformed(ActionEvent(card, ActionEvent.ACTION_PERFORMED, key))
    }

    private fun exercise(
        chart: HierarchyColumnsPanel,
        broad: String,
        narrower: String,
        leaf: String,
        leafPaths: List<String> = listOf("src/a.kt"),
    ) {
        var released = 0
        var remembered = emptyList<String>()
        val preview =
            HierarchyPreviewPanel(chart, JPanel(), project, remember = { remembered = it }, createViewer = {
                object : JPanel(), Disposable {
                    override fun dispose() {
                        released++
                    }
                }
            })

        fun event(
            name: String,
            type: Int,
        ) {
            val component = chart.components.single { it.name == name }
            component.dispatchEvent(MouseEvent(component, type, 0, 0, 2, 2, 1, false, MouseEvent.BUTTON1))
            preview.flushHover()
        }

        fun shown() =
            descendants(preview)
                .mapNotNull { it.name?.takeIf { name -> name.startsWith("hierarchy-preview:") } }
                .map { it.removePrefix("hierarchy-preview:") }
        try {
            event(broad, MouseEvent.MOUSE_ENTERED)
            val expectedBroad =
                chart.previewScopes.entries
                    .single { it.key.name == broad }
                    .value
                    .map { it.path }
            assertEquals(expectedBroad, shown())
            event(narrower, MouseEvent.MOUSE_CLICKED)
            assertEquals(listOf("src/a.kt", "src/b.kt"), shown())
            event(leaf, MouseEvent.MOUSE_ENTERED)
            assertEquals(leafPaths, shown())
            assertEquals(leafPaths, remembered)
            val before = released
            event(leaf, MouseEvent.MOUSE_ENTERED)
            assertEquals("Repeated hover keeps viewers", before, released)
        } finally {
            Disposer.dispose(preview)
        }
        assertTrue(released > 0)
    }

    private fun descendants(component: Container): List<Component> =
        component.components.flatMap {
            listOf(it) + if (it is Container) descendants(it) else emptyList()
        }
}
