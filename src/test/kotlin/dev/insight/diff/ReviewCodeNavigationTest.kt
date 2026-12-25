package dev.insight.diff

import com.intellij.diff.tools.fragmented.UnifiedDiffTool
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.simple.SimpleDiffTool
import com.intellij.diff.tools.simple.SimpleDiffViewer
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.impl.NonBlockingReadActionImpl
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import dev.insight.agent.SourceSide
import dev.insight.codereview.CodeFileFullText
import dev.insight.codereview.CodeReviewWorkspace
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.embeddedPickerEvidence
import dev.insight.model.CodeFile
import dev.insight.model.CodeScope
import dev.insight.model.CodeSnapshot
import dev.insight.model.ReviewFile
import dev.insight.model.reviewFingerprint
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.ui.DiffSourceEditor
import dev.insight.review.ui.ReviewCodeNavigation
import javax.swing.JPanel

class ReviewCodeNavigationTest : FileEditorManagerTestCase() {
    fun testEmbeddedPickerInheritsReviewContextAndRetainsItsCapturedDiff() {
        val before = "old\n"
        val file =
            ReviewFile(
                "src/new.txt",
                "/src/new.txt",
                "src/old.txt",
                "renamed",
                "@@ -1 +1 @@",
                "v1",
                before,
                "new\n",
            )
        val actions = ContextSummaryActions({ _, _ -> true }, { _, _ -> true })
        val page = JPanel()
        val editor = JPanel().also(page::add)
        ReviewCodeNavigation.useContext(page) { location ->
            assertEquals("src/old.txt", location.path)
            ContextData().put(ContextKeys.SUMMARY_GENERATION, actions)
        }
        val location = ReviewCodeLocation("src/old.txt", before, 1, 0, side = SourceSide.BEFORE, reviewFile = file)
        val context = ReviewCodeNavigation.reviewContext(editor, location)
        assertSame(actions, context[ContextKeys.SUMMARY_GENERATION])
        assertSame(file, context[ContextKeys.REVIEW_FILE])
    }

    fun testSnapshotValidationIncludesUnsavedEditsAndInvalidCoordinates() {
        val file = myFixture.addFileToProject("src/read.txt", "heading\n\ttarget()\nlast\n").virtualFile
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        val full = ReviewCodeLocation("src/read.txt", document.text, 2, 1, file.path)
        assertEquals(file to document.text.indexOf("target"), full.resolve(project))
        assertNull(full.copy(line = 5).resolve(project))
        assertNull(full.copy(column = 99).resolve(project))
        assertNull(full.copy(path = "missing.txt", absolutePath = null).resolve(project))
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "new line\n") }
        assertNull(full.resolve(project))
        val actions = ReviewCodeNavigation.actions(project) { full }
        for (action in actions) {
            val event = TestActionEvent.createTestEvent(action)
            action.update(event)
            assertFalse(event.presentation.isEnabled)
            action.actionPerformed(event)
            settle()
        }
        assertEmpty(FileEditorManager.getInstance(project).openFiles.toList())
    }

    fun testPresentationNeverLoadsDocumentsAndInvocationRejectsSameLengthStaleText() {
        val source = myFixture.addFileToProject("src/same.txt", "heading\n\ttarget()\n")
        val file = source.virtualFile
        val stale = ReviewCodeLocation("src/same.txt", "HEADING\n\ttarget()\n", 2, 1, file.path)
        val manager = FileDocumentManager.getInstance()
        assertNull("Precondition: document not loaded", manager.getCachedDocument(file))
        val actions = ReviewCodeNavigation.actions(project) { stale }
        val events =
            actions.map { action ->
                TestActionEvent.createTestEvent(action).also {
                    action.update(it)
                    assertTrue("Unloaded files are optimistic", it.presentation.isEnabled)
                }
            }
        assertNull("Updating must not load the document", manager.getCachedDocument(file))
        actions.zip(events).forEach { (action, event) ->
            action.actionPerformed(event)
            settle()
        }
        assertEmpty(FileEditorManager.getInstance(project).openFiles.toList())
        // Once the document is loaded, presentation compares its text (cached per modification stamp).
        manager.getDocument(file)
        for (action in ReviewCodeNavigation.actions(project) { stale }) {
            val event = TestActionEvent.createTestEvent(action)
            action.update(event)
            assertFalse(event.presentation.isEnabled)
        }
    }

    private fun settle() {
        NonBlockingReadActionImpl.waitForAsyncTaskCompletion()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    fun testSnippetRequiresMatchingWholeFileEvenWhenItsDisplayedLinesMatch() {
        val before = "old heading\n\ttarget()\n"
        val after = "new heading\n\ttarget()\n"
        val source = myFixture.addFileToProject("src/read.txt", after)
        val file = ReviewFile("src/read.txt", source.virtualFile.path, null, "modified", "", "v1", before, after)
        for (old in listOf(false, true)) {
            val range = dev.insight.review.ReviewSourceRange(file.path, 2, 2, if (old) SourceSide.BEFORE else SourceSide.AFTER)
            val block = resolveSourceBlock(ReviewSnapshot(listOf(file), emptyList()), range)
            val view = DiffSourceEditor(block, project)
            try {
                assertEquals("\ttarget()", block.text)
                val location = view.locationAt(0, 1)!!
                assertEquals(2, location.line)
                if (old) {
                    assertNull(location.resolve(project))
                } else {
                    assertEquals(source.virtualFile to after.indexOf("target"), location.resolve(project))
                }
                assertNull(view.locationAt(1, 1))
            } finally {
                view.dispose()
            }
        }
    }

    fun testCodeBlockLocationReadsTheBackingFileOnlyInTheBackground() {
        val text = "fun a() = 1\nfun b() = 2\n"
        var reads = 0
        var available = true

        fun deferred() =
            CodeFile.deferred(
                path = "src/a.kt",
                absolutePath = "/repo/src/a.kt",
                fingerprint = reviewFingerprint("code", "src/a.kt", text),
                chunks = emptyList(),
                stamp = 1,
                length = text.length.toLong(),
                fileTypeName = null,
                lineCount = 2,
                textLength = text.length,
                utf8Size = text.length,
                store = null,
            ) {
                reads++
                text.takeIf { available }
            }
        val file = deferred()
        val range = ReviewSourceRange("src/a.kt", 2, 2, SourceSide.CURRENT)

        fun block(file: CodeFile) = ReviewSourceBlock(range, "fun b() = 2", CodeFileFullText(file), file.absolutePath)
        val view = DiffSourceEditor(block(file), project)
        try {
            val location = view.locationAt(0, 4)!!
            // A reload replaces the file object, not its version.
            assertTrue(location.isIn(deferred()))
            assertFalse(location.isIn(CodeFile("src/a.kt", "/repo/src/a.kt", "changed\n")))
            embeddedPickerEvidence(location, listOf(file), null)
            assertEquals("Popup handlers must not read the file", 0, reads)
            assertEquals(2, location.line)
            assertEquals(text, location.text)
            assertEquals(1, reads)
        } finally {
            view.dispose()
        }
        available = false
        val gone = DiffSourceEditor(block(deferred()), project)
        try {
            assertNull(ReviewCodeNavigation.buildContextPick(project, gone.locationAt(0, 4)!!, ContextData()))
        } finally {
            gone.dispose()
        }
    }

    fun testPaintedTabsMapToSourceCharactersAndExcludeGuttersAndEmptySpace() {
        val text = "\t\ttarget()"

        fun column(x: Int) = ReviewCodeNavigation.columnAt(text, x) { it.length * 10 }
        assertNull(column(-1))
        assertEquals(0, column(39))
        assertEquals(1, column(40))
        assertEquals(2, column(80))
        assertEquals(3, column(90))
        assertNull(column(160))
    }

    fun testGoToDeclarationDelegatesWithTheRealProjectEditorAndSymbol() {
        val source = myFixture.addFileToProject("src/Caller.java", "class Caller { void target() {} void call() { target(); } }")
        val text = source.text
        val location = ReviewCodeLocation("src/Caller.java", text, 1, text.lastIndexOf("target"), source.virtualFile.path)
        val action = ReviewCodeNavigation.actions(project) { location }.first()
        val event = TestActionEvent.createTestEvent(action)
        action.update(event)
        assertTrue(event.presentation.isEnabled)
        action.actionPerformed(event)
        settle()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val editor = FileEditorManager.getInstance(project).selectedTextEditor!!
        assertEquals(source.virtualFile, FileDocumentManager.getInstance().getFile(editor.document))
        assertEquals(text.indexOf("target"), editor.caretModel.offset)
    }

    fun testFindUsagesUsesTheNativeResultsView() {
        val source = myFixture.addFileToProject("src/Caller.java", "class Caller { void call() { int value = 0; value++; value++; } }")
        val text = source.text
        val location = ReviewCodeLocation("src/Caller.java", text, 1, text.indexOf("value"), source.virtualFile.path)
        val action = ReviewCodeNavigation.actions(project) { location }.last()
        val event = TestActionEvent.createTestEvent(action)
        action.update(event)
        assertTrue(event.presentation.isEnabled)
        action.actionPerformed(event)
        settle()
        val manager =
            com.intellij.usages.UsageViewManager
                .getInstance(project)
        PlatformTestUtil.waitWithEventsDispatching("Native Find Usages results", {
            manager.selectedUsageView?.usages?.size == 2
        }, 10)
        assertEquals(2, manager.selectedUsageView!!.usages.size)
    }

    fun testNativeDiffNavigationMapsBothLayoutsAndRejectsTheHistoricalSide() {
        val before = "class C {\n\tvoid oldName() {}\n}\n"
        val after = "class C {\n\tvoid newName() {}\n}\n"
        val source = myFixture.addFileToProject("src/C.java", after)
        val file = ReviewFile("src/C.java", source.virtualFile.path, null, "modified", "", "v1", before, after)
        val settings =
            com.intellij.diff.impl.DiffSettingsHolder.DiffSettings
                .getSettings()
        val originalToolOrder = settings.diffToolsOrder.toList()
        val embedded = DiffFileEditor(file, project)
        try {
            for (tool in listOf(SimpleDiffTool.INSTANCE, UnifiedDiffTool.INSTANCE)) {
                embedded.panel.switchToDiffTool(tool)
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                val viewer = embedded.panel.activeViewer!!
                if (viewer is UnifiedDiffViewer) viewer.rediff(true)
                for (old in listOf(false, true)) {
                    val editor =
                        when (viewer) {
                            is SimpleDiffViewer -> if (old) viewer.editor1 else viewer.editor2
                            is UnifiedDiffViewer -> viewer.editor
                            else -> error("Unexpected viewer")
                        }
                    val needle = if (old) "oldName" else "newName"
                    editor.caretModel.moveToOffset(editor.document.text.indexOf(needle))
                    // Match the action system's UI snapshot, which includes UiDataProvider parents.
                    val context =
                        com.intellij.openapi.actionSystem.impl.Utils
                            .createAsyncDataContext(editor.contentComponent)
                    val event = TestActionEvent.createTestEvent(context)
                    assertNotNull(
                        "Request in ${viewer.javaClass.simpleName}",
                        event.getData(com.intellij.diff.tools.util.DiffDataKeys.DIFF_REQUEST),
                    )
                    assertNotNull("Editor in ${viewer.javaClass.simpleName}", event.getData(CommonDataKeys.EDITOR))
                    assertNotNull(
                        "Viewer in ${viewer.javaClass.simpleName}",
                        event.getData(com.intellij.diff.tools.util.DiffDataKeys.DIFF_VIEWER),
                    )
                    val location = reviewDiffLocation(event)!!
                    assertEquals(2, location.line)
                    assertEquals(6, location.column)
                    assertEquals(if (old) before else after, location.text)
                    if (old) {
                        assertNull(location.resolve(project))
                    } else {
                        assertEquals(source.virtualFile to after.indexOf(needle), location.resolve(project))
                    }
                    val group = ActionManager.getInstance().getAction("Insight.ReviewDiffNavigation") as ReviewDiffNavigationGroup
                    group.update(event)
                    assertTrue(event.presentation.isVisible)
                    val action = group.getChildren(event).first()
                    action.update(event)
                    assertEquals(!old, event.presentation.isEnabled)
                }
            }
        } finally {
            Disposer.dispose(embedded)
            settings.diffToolsOrder = originalToolOrder
        }
    }

    fun testBuildContextPickForReviewFileProducesDiffScopes() {
        val before = "fun run() {\n    val x = 1\n}\n"
        val after = "fun run() {\n    val x = 2\n}\n"
        val patch = "@@ -1,3 +1,3 @@\n fun run() {\n-    val x = 1\n+    val x = 2\n }\n"
        val file = ReviewFile("src/Run.kt", "/repo/src/Run.kt", null, "modified", patch, "v1", before, after)
        val location = ReviewCodeLocation("src/Run.kt", after, 2, 4, file.absolutePath, SourceSide.AFTER, reviewFile = file)
        val pick = ReviewCodeNavigation.buildContextPick(project, location, ContextData())!!
        assertTrue(pick.candidates.any { it.kind == ContextScopeKind.HUNK })
        assertTrue(pick.candidates.any { it.kind == ContextScopeKind.FILE_DIFF })
        assertEquals(file, pick.data[ContextKeys.REVIEW_FILE])
    }

    fun testCodeReviewTabEmbeddedReviewContextProvidesDestinationsAndCodeWall() {
        val text = "fun a() = 1\n"
        val codeFile = CodeFile("src/a.kt", "/repo/src/a.kt", text, "v1")
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(CodeSnapshot(CodeScope("src", "/repo/src"), listOf(codeFile)))
            val page = tab.canvas.editorPage(CanvasTabKey.Atoms)
            val location = ReviewCodeLocation(codeFile.path, text, 1, 0, codeFile.absolutePath)
            val context = ReviewCodeNavigation.reviewContext(page, location)
            assertTrue(context[ContextKeys.REVIEW_DESTINATIONS]?.containsKey(ReviewDestination.ATOMS) == true)
            assertTrue(ContextKeys.OPEN_ON_CODE_WALL in context)
            context[ContextKeys.OPEN_ON_CODE_WALL]!!.invoke(
                CodeContext(ContextScopeKind.FILE, "File a.kt", codeFile.path, codeFile.absolutePath, null, SourceSide.CURRENT, text),
            )
            assertEquals(CanvasTabKey.Wall, tab.canvas.selectedKey)
        } finally {
            Disposer.dispose(tab)
        }
    }
}
