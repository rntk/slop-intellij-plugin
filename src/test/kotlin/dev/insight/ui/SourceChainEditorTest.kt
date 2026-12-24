package dev.insight.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.util.ui.UIUtil
import dev.insight.testing.selfAndDescendants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.awt.Component
import java.awt.Container
import java.awt.Point
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities

class SourceChainEditorTest : FileEditorManagerTestCase() {
    private fun layout(component: Component) {
        if (component is Container) {
            component.doLayout()
            component.components.forEach(::layout)
        }
    }

    fun testProviderOpensRepeatedFilesAtIndependentPositionsUsingUnsavedDocumentsAndReleasesEditors() {
        val source = myFixture.configureByText("Flow.java", "class Flow {\n void entry() {}\n void step() {}\n}").virtualFile
        val document = FileDocumentManager.getInstance().getDocument(source)!!
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(document.textLength, "\n// unsaved") }
        val before = EditorFactory.getInstance().allEditors.toSet()
        val manager = FileEditorManager.getInstance(project)
        openSourceChain(
            project,
            listOf(
                SourceChainLocation("Flow.java", "entry", 1, file = source, summary = "Calls <step>.\nKeeps the flow moving."),
                SourceChainLocation("Flow.java", "step", 2, 3, source),
            ),
            "entry → step",
        )
        val file = manager.openFiles.filterIsInstance<SourceChainFile>().single()
        try {
            assertEquals("Side by side: entry → step", file.name)
            assertFalse(file.isWritable)
            val summaries =
                selfAndDescendants(manager.getSelectedEditor(file)!!.component)
                    .filterIsInstance<JTextArea>()
                    .filter { it.name == "source-chain-summary" }
            assertEquals(listOf("Calls <step>.\nKeeps the flow moving."), summaries.map { it.text })
            assertFalse(summaries.single().isEditable)
            assertTrue(summaries.single().lineWrap)
            val viewers = EditorFactory.getInstance().allEditors.filter { it !in before }
            assertEquals(2, viewers.size)
            assertEquals(listOf(1, 2), viewers.map { it.caretModel.logicalPosition.line }.sorted())
            viewers.forEach {
                assertTrue(it.isViewer)
                assertSame(document, it.document)
                assertTrue(it.document.text.endsWith("// unsaved"))
            }
            val ranged = viewers.single { it.caretModel.logicalPosition.line == 2 }
            assertTrue(
                ranged.markupModel.allHighlighters.any {
                    it.startOffset == document.getLineStartOffset(2) && it.endOffset == document.getLineEndOffset(3)
                },
            )
        } finally {
            manager.closeFile(file)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    fun testMissingSourcesAndStaleLinesDoNotPreventOtherColumnsFromOpening() {
        val source = myFixture.configureByText("Short.java", "class Short {}").virtualFile
        val before = EditorFactory.getInstance().allEditors.toSet()
        val editor =
            SourceChainEditorProvider().createEditor(
                project,
                SourceChainFile(
                    listOf(
                        SourceChainLocation("gone.java", "gone", 50, summary = " \n"),
                        SourceChainLocation("Short.java", "short", 500, 600, source),
                    ),
                    "stale",
                ),
            )
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "Missing source should finish resolving",
                {
                    selfAndDescendants(editor.component).filterIsInstance<JLabel>().any { it.text == "Source is no longer available." } &&
                        EditorFactory.getInstance().allEditors.any { it !in before }
                },
                10,
            )
            assertFalse(selfAndDescendants(editor.component).any { it.name == "source-chain-summary" })
            val viewer = EditorFactory.getInstance().allEditors.single { it !in before }
            assertEquals(0, viewer.caretModel.logicalPosition.line)
            val picker = selfAndDescendants(editor.component).filterIsInstance<JComboBox<*>>().single()
            picker.selectedIndex = 1
            assertEquals(0, viewer.caretModel.logicalPosition.line)
        } finally {
            Disposer.dispose(editor)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    fun testLongChainsLoadOnlyNearbyEditorsAndReleaseThemWhenMovingBetweenSteps() {
        val source = myFixture.configureByText("Many.java", (0..20).joinToString("\n") { "// line $it" }).virtualFile
        val before = EditorFactory.getInstance().allEditors.toSet()
        val editor =
            SourceChainEditorProvider().createEditor(
                project,
                SourceChainFile(
                    (0..20).map { SourceChainLocation("Many.java", "Step $it", it, file = source) },
                    "long chain",
                ),
            )
        try {
            assertTrue(EditorFactory.getInstance().allEditors.count { it !in before } <= 3)
            editor.component.setSize(1100, 800)
            layout(editor.component)
            val picker = selfAndDescendants(editor.component).filterIsInstance<JComboBox<*>>().single()
            picker.selectedIndex = 18
            val shown = EditorFactory.getInstance().allEditors.filter { it !in before }
            assertTrue(shown.any { it.caretModel.logicalPosition.line == 18 })
            assertTrue(shown.size <= 6)
            assertFalse(shown.any { it.caretModel.logicalPosition.line == 0 })
        } finally {
            Disposer.dispose(editor)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    fun testEmptySourceDocumentsCanBeLoadedAndSelected() {
        val source = myFixture.configureByText("Empty.java", "").virtualFile
        val document = FileDocumentManager.getInstance().getDocument(source)!!
        assertEquals(0, document.lineCount)
        val before = EditorFactory.getInstance().allEditors.toSet()
        val editor =
            SourceChainEditorProvider().createEditor(
                project,
                SourceChainFile(
                    listOf(
                        SourceChainLocation("Empty.java", "first", 50, 60, source),
                        SourceChainLocation("Empty.java", "second", 100, 110, source),
                    ),
                    "empty",
                ),
            )
        try {
            val picker = selfAndDescendants(editor.component).filterIsInstance<JComboBox<*>>().single()
            picker.selectedIndex = 1
            UIUtil.dispatchAllInvocationEvents()
            val viewers = EditorFactory.getInstance().allEditors.filter { it !in before }
            assertEquals(2, viewers.size)
            viewers.forEach {
                assertSame(document, it.document)
                assertEquals(0, it.caretModel.offset)
                assertEmpty(it.markupModel.allHighlighters.toList())
            }
        } finally {
            Disposer.dispose(editor)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    fun testExplicitNavigationOverridesSavedScrollWhilePassiveLoadingRestoresIt() {
        val source = myFixture.configureByText("Scroll.java", (0..500).joinToString("\n") { "// line $it" }).virtualFile
        val before = EditorFactory.getInstance().allEditors.toSet()
        val editor =
            SourceChainEditorProvider().createEditor(
                project,
                SourceChainFile(
                    (0..20).map { SourceChainLocation("Scroll.java", "Step $it", it + 10, file = source) },
                    "scroll",
                ),
            )
        try {
            editor.component.setSize(1100, 800)
            layout(editor.component)
            UIUtil.dispatchAllInvocationEvents()
            val picker = selfAndDescendants(editor.component).filterIsInstance<JComboBox<*>>().single()
            val scroll = selfAndDescendants(editor.component).filterIsInstance<JScrollPane>().first()

            fun firstViewer() =
                EditorFactory.getInstance().allEditors.single {
                    it !in before && it.caretModel.logicalPosition.line == 10
                }
            val original = firstViewer()
            original.scrollingModel.disableAnimation()
            original.scrollingModel.scrollVertically(2000)
            val savedOffset = original.scrollingModel.verticalScrollOffset
            assertTrue(savedOffset > 1000)

            picker.selectedIndex = 18
            assertTrue(original.isDisposed)
            scroll.viewport.viewPosition = Point(0, 0)
            layout(editor.component)
            UIUtil.dispatchAllInvocationEvents()
            val restored = firstViewer()
            assertEquals(savedOffset, restored.scrollingModel.verticalScrollOffset)

            picker.selectedIndex = 18
            assertTrue(restored.isDisposed)
            picker.selectedIndex = 0
            layout(editor.component)
            UIUtil.dispatchAllInvocationEvents()
            val focused = firstViewer()
            assertTrue(focused.scrollingModel.verticalScrollOffset < savedOffset)
            assertTrue(focused.scrollingModel.visibleArea.contains(focused.offsetToXY(focused.caretModel.offset)))
        } finally {
            Disposer.dispose(editor)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    fun testUncachedDocumentsLoadAsynchronouslyWithoutBlockingEdt() {
        val uncached = myFixture.addFileToProject("Uncached.java", "class Uncached {\n  void run() {}\n}").virtualFile
        assertNull("Precondition: document should not be cached yet", FileDocumentManager.getInstance().getCachedDocument(uncached))
        val before = EditorFactory.getInstance().allEditors.toSet()
        val editor =
            SourceChainEditorProvider().createEditor(
                project,
                SourceChainFile(
                    listOf(
                        SourceChainLocation("Uncached.java", "run", 1),
                    ),
                    "uncached",
                ),
            )
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "Uncached document should load asynchronously",
                { EditorFactory.getInstance().allEditors.any { it !in before } },
                10,
            )
            val viewer = EditorFactory.getInstance().allEditors.single { it !in before }
            assertEquals(1, viewer.caretModel.logicalPosition.line)
        } finally {
            Disposer.dispose(editor)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    fun testReleasingAColumnDuringItsReadThenLoadingAgainAttachesOneEditor() {
        val source = myFixture.configureByText("Late.java", "class Late {}").virtualFile
        val document = FileDocumentManager.getInstance().getDocument(source)!!
        val before = EditorFactory.getInstance().allEditors.toSet()
        val scope = uiCoroutineScope(project)
        val reads = mutableListOf<CompletableDeferred<Unit>>()
        val column =
            object : SourceColumnViewer(project, scope, JPanel()) {
                override fun immediate(): ColumnSource? = null

                override suspend fun read(): ColumnSource {
                    val gate = CompletableDeferred<Unit>()
                    reads += gate
                    // Like a blocking read, it finishes even after its column was released.
                    withContext(Dispatchers.IO) { withContext(NonCancellable) { gate.await() } }
                    return ColumnSource.Text(
                        document,
                        { EditorHighlighterFactory.getInstance().createEditorHighlighter(project, source) },
                        { null },
                    )
                }

                override fun configure(viewer: EditorEx) = Unit

                override fun targetOffset(document: Document): Int? = null
            }

        fun await(
            message: String,
            condition: () -> Boolean,
        ) = PlatformTestUtil.waitWithEventsDispatching(message, condition, 10)
        try {
            column.load()
            await("The first read should start") { reads.size == 1 }
            column.release()
            column.load()
            await("The second read should start") { reads.size == 2 }
            reads[1].complete(Unit)
            await("The second read should attach") { column.editor != null }
            val attached = column.editor!!
            // The released read finishes last.
            reads[0].complete(Unit)
            await("Both loads should finish") {
                scope.coroutineContext.job.children
                    .none()
            }

            assertSame(attached, column.editor)
            assertEquals(listOf(attached), EditorFactory.getInstance().allEditors.filter { it !in before })
        } finally {
            reads.forEach { it.complete(Unit) }
            column.release()
            scope.cancel()
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    fun testFocusFollowsTheSelectedStepAndReturnsToItWhenTheFocusedColumnIsReleased() {
        val source = myFixture.configureByText("Focus.java", (0..20).joinToString("\n") { "// line $it" }).virtualFile
        val before = EditorFactory.getInstance().allEditors.toSet()
        val editor =
            SourceChainEditorProvider().createEditor(
                project,
                SourceChainFile((0..20).map { SourceChainLocation("Focus.java", "Step $it", it, file = source) }, "focus"),
            )
        try {
            editor.component.setSize(1100, 800)
            layout(editor.component)

            fun viewer(line: Int) =
                EditorFactory.getInstance().allEditors.single { it !in before && it.caretModel.logicalPosition.line == line }
            val first = viewer(0).contentComponent
            assertSame(first, editor.preferredFocusedComponent)
            val picker = selfAndDescendants(editor.component).filterIsInstance<JComboBox<*>>().single()
            picker.selectedIndex = 1
            assertSame("A loaded neighbor takes focus once selected", viewer(1).contentComponent, editor.preferredFocusedComponent)
            picker.selectedIndex = 18
            assertFalse(SwingUtilities.isDescendingFrom(first, editor.component))
            assertSame(viewer(18).contentComponent, editor.preferredFocusedComponent)
            assertSame(viewer(18).contentComponent, restoredFocus(editor.component, first))
        } finally {
            Disposer.dispose(editor)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }
}
