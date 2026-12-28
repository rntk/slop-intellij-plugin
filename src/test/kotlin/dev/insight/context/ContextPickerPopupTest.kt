package dev.insight.context

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.SourceSide
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.testing.descendants
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.KeyStroke

/** The picker panel built without a popup: scopes, a preview that follows them, and actions filtered per scope. */
class ContextPickerPopupTest : BasePlatformTestCase() {
    private val text = "class A {\n  void run() {\n    int x = 1;\n  }\n}\n"
    private val candidates =
        sourceScopes(
            "src/A.java",
            null,
            text,
            3,
            null,
            listOf(SymbolSpan(ContextSymbol("run", "A.run", "function"), 2..4)),
            null,
        )

    private val explore =
        StubContextAction("test.explore", "Explore", "Explore symbol") { it.context.kind == ContextScopeKind.SYMBOL }
    private val copy = StubContextAction("test.copy", "Copy", "Copy it")

    private val ran = mutableListOf<Pair<ContextAction, ContextRequest>>()

    private fun picker(data: ContextData = ContextData()): ContextPicker {
        ContextActionRegistry.getInstance().register(explore, testRootDisposable)
        ContextActionRegistry.getInstance().register(copy, testRootDisposable)
        return buildContextPicker(
            project,
            candidates,
            defaultScopeIndex(candidates),
            ContextOrigin.EDITOR,
            data,
            null,
            testRootDisposable,
        ) { action, request -> ran += action to request }
    }

    private fun ContextPicker.fakeIds() = listedActions.map { it.id }.filter { it.startsWith("test.") }

    /** Selects the row of [action] in the action list, which also lists the registered built-in actions. */
    private fun ContextPicker.select(action: ContextAction) {
        actions.selectedIndex =
            (0 until actions.model.size).first { (actions.model.getElementAt(it) as? PickerRow.Item)?.action === action }
    }

    private fun press(
        component: JComponent,
        stroke: String,
    ) = component.getActionForKeyStroke(KeyStroke.getKeyStroke(stroke))!!.actionPerformed(ActionEvent(component, 0, null))

    fun testPanelListsScopesWithTheDefaultSelectedAndItsPreview() {
        val picker = picker()
        assertEquals("insight-context-picker", picker.component.name)
        val names = descendants(picker.component).mapNotNull { it.name }
        assertTrue(
            names.toString(),
            names.containsAll(listOf("insight-context-scopes", "insight-context-actions", "insight-context-preview")),
        )
        val rows = (0 until picker.scopes.model.size).map { picker.scopes.model.getElementAt(it) }
        assertEquals(listOf("At cursor", "Files and folders"), rows.filterIsInstance<PickerRow.Header>().map { it.group })
        assertEquals(candidates.indices.toList(), rows.filterIsInstance<PickerRow.Scope>().map { it.candidateIndex })
        assertEquals(ContextScopeKind.SYMBOL, picker.selectedContext!!.kind)
        assertEquals(candidates[1].text, picker.preview.document.text)
        assertTrue(picker.preview.isViewer)
    }

    fun testScopeHeadersAreSkippedAndOriginalIndicesStillIdentifyCandidates() {
        val summary = candidates.last().copy(kind = ContextScopeKind.SUMMARY, text = "Summary")
        val mixed = listOf(candidates.first(), summary, candidates.last())
        val picker =
            buildContextPicker(project, mixed, 1, ContextOrigin.EDITOR, ContextData(), null, testRootDisposable) { a, r ->
                ran += a to r
            }
        assertSame(summary, picker.selectedContext)
        assertTrue(picker.isShowingSummaryPreview)
        picker.scopes.selectedIndex = 0
        assertSame(summary, picker.selectedContext)
        press(picker.scopes, "UP")
        assertSame(mixed.last(), picker.selectedContext)
        assertFalse(picker.isShowingSummaryPreview)
        press(picker.scopes, "DOWN")
        assertSame(summary, picker.selectedContext)
        press(picker.scopes, "ENTER")
        assertSame(summary, ran.single().second.context)
        assertEquals(mixed, ran.single().second.candidates)
        press(picker.scopes, "HOME")
        assertSame(mixed.first(), picker.selectedContext)
        press(picker.scopes, "END")
        assertSame(summary, picker.selectedContext)
        press(picker.scopes, "PAGE_UP")
        assertTrue(picker.scopes.selectedValue is PickerRow.Scope)
        press(picker.scopes, "PAGE_DOWN")
        assertSame(summary, picker.selectedContext)
        press(picker.filter.textEditor, "END")
        assertTrue(picker.actions.selectedValue is PickerRow.Item)
        press(picker.filter.textEditor, "HOME")
        assertTrue(picker.actions.selectedValue is PickerRow.Item)
    }

    fun testScopeChangeRefiltersActionsAndPreview() {
        val picker = picker()
        assertEquals(listOf("test.explore", "test.copy"), picker.fakeIds())
        picker.selectScope(0)
        assertEquals(ContextScopeKind.LINE, picker.selectedContext!!.kind)
        assertEquals(candidates[0].text, picker.preview.document.text)
        assertEquals(listOf("test.copy"), picker.fakeIds())
        picker.selectScope(candidates.lastIndex)
        assertEquals(text, picker.preview.document.text)
        picker.select(copy)
        assertEquals("test.copy", picker.selectedAction!!.id)
        picker.selectScope(1)
        assertEquals("The chosen action stays chosen when it is still listed", "test.copy", picker.selectedAction!!.id)
    }

    fun testActionHeadersCannotBeSelectedAndArrowKeysSkipThem() {
        val picker = picker()
        val first = picker.selectedAction!!
        press(picker.actions, "DOWN")
        assertNotSame(first, picker.selectedAction)
        assertTrue(picker.actions.selectedValue is PickerRow.Item)
        press(picker.actions, "UP")
        assertSame(first, picker.selectedAction)
        picker.actions.selectedIndex =
            (0 until picker.actions.model.size).first { picker.actions.model.getElementAt(it) is PickerRow.Header }
        assertTrue("A header stays unselected", picker.actions.selectedValue is PickerRow.Item)
    }

    fun testEnterRunsTheSelectedActionWithTheSelectedContext() {
        val data = ContextData().put(ContextKeys.OFFSET, 7)
        val picker = picker(data)
        picker.actions.selectedIndex =
            (0 until picker.actions.model.size).first {
                (picker.actions.model.getElementAt(it) as? PickerRow.Item)?.action === explore
            }
        press(picker.scopes, "ENTER")
        val (action, request) = ran.single()
        assertSame(explore, action)
        assertSame(candidates[1], request.context)
        assertEquals(candidates, request.candidates)
        assertEquals(ContextOrigin.EDITOR, request.origin)
        assertEquals(7, request.data[ContextKeys.OFFSET])
        assertEquals(SourceSide.CURRENT, request.context.side)
        assertEquals(
            "The picker closes before performing; running only hands the action over",
            emptyList<ContextRequest>(),
            explore.performed,
        )
    }

    fun testEnterInTheActionListAndAClickRun() {
        val picker = picker()
        picker.selectScope(0)
        picker.select(copy)
        press(picker.actions, "ENTER")
        assertSame(copy, ran.single().first)
        assertSame(candidates[0], ran.single().second.context)
        ran.clear()
        picker.actions.setSize(300, 200)
        val index =
            (0 until picker.actions.model.size).first {
                (
                    picker.actions.model.getElementAt(
                        it,
                    ) as? PickerRow.Item
                )?.action === copy
            }
        val at = picker.actions.getCellBounds(index, index).let { java.awt.Point(it.x + 5, it.y + it.height / 2) }
        picker.actions.dispatchEvent(MouseEvent(picker.actions, MouseEvent.MOUSE_CLICKED, 0L, 0, at.x, at.y, 1, false, MouseEvent.BUTTON1))
        assertSame(copy, ran.single().first)
    }

    fun testTypingFiltersActionsSelectsTheBestMatchAndEnterRunsIt() {
        val picker = picker()
        val typed = KeyEvent(picker.actions, KeyEvent.KEY_TYPED, 0L, 0, KeyEvent.VK_UNDEFINED, 'c')
        val passed = mutableListOf<KeyEvent>()
        picker.typeToFilter(typed) { passed += it }
        assertEquals("c", picker.filter.text)
        assertTrue(typed.isConsumed)
        val enter = KeyEvent(picker.actions, KeyEvent.KEY_TYPED, 0L, 0, KeyEvent.VK_UNDEFINED, '\n')
        picker.typeToFilter(enter) { passed += it }
        assertEquals("Control characters stay with the list", listOf(enter), passed)
        picker.filter.text = "copy it"
        assertEquals(listOf(copy), picker.listedActions)
        assertSame(copy, picker.selectedAction)
        picker.selectScope(0)
        assertEquals("The filter stays for another scope", listOf(copy), picker.listedActions)
        press(picker.filter.textEditor, "ENTER")
        assertSame(copy, ran.single().first)
        assertSame(candidates[0], ran.single().second.context)
    }

    fun testAFilterWithoutMatchesShowsItsNoteAndRunsNothing() {
        val picker = picker()
        picker.filter.text = "zzzzqq"
        assertEquals(
            listOf<PickerRow>(PickerRow.NoMatch),
            (0 until picker.actions.model.size).map { picker.actions.model.getElementAt(it) },
        )
        assertNull(picker.selectedAction)
        press(picker.filter.textEditor, "DOWN")
        assertFalse(picker.runSelected())
        picker.filter.text = ""
        assertEquals(listOf("test.explore", "test.copy"), picker.fakeIds())
    }

    fun testNoSelectedActionRunsNothing() {
        val picker =
            buildContextPicker(project, emptyList(), 0, ContextOrigin.OTHER, ContextData(), null, testRootDisposable) { a, r ->
                ran +=
                    a to r
            }
        assertNull(picker.selectedContext)
        assertFalse(picker.runSelected())
        assertTrue(ran.isEmpty())
        assertEquals("", picker.preview.document.text)
    }

    fun testPatchPreviewShowsNoLineNumbers() {
        val patch =
            CodeContext(ContextScopeKind.HUNK, "Hunk", "a.kt", null, 1..2, SourceSide.AFTER, "@@ -1 +1 @@\n-a\n+b\n", isPatch = true)
        val picker =
            buildContextPicker(project, listOf(patch), 0, ContextOrigin.IDE_DIFF, ContextData(), null, testRootDisposable) { _, _ -> }
        assertEquals(patch.text, picker.preview.document.text)
        assertFalse("Patch rows are not numbered source lines", picker.preview.settings.isLineNumbersShown)
    }

    fun testFileSetPreviewListsPathsWhileActionsKeepTheContent() {
        val files =
            CodeContext(
                ContextScopeKind.CHANGE,
                "Selected files",
                null,
                null,
                null,
                SourceSide.CURRENT,
                "class A\nclass B\n",
                files = listOf("src/A.kt", "src/B.kt"),
            )
        val picker =
            buildContextPicker(project, listOf(files), 0, ContextOrigin.OTHER, ContextData(), null, testRootDisposable) { _, _ -> }
        assertEquals("src/A.kt\nsrc/B.kt", picker.preview.document.text)
        assertSame(files, picker.selectedContext)
    }

    fun testPreviewEditorIsReleasedWithTheParent() {
        val parent = Disposer.newDisposable()
        val picker = buildContextPicker(project, candidates, 0, ContextOrigin.EDITOR, ContextData(), null, parent) { _, _ -> }
        assertFalse(picker.preview.isDisposed)
        Disposer.dispose(parent)
        assertTrue(picker.preview.isDisposed)
    }

    fun testSummaryScopeRendersLinkedMarkdownAndRestoresCodePreview() {
        myFixture.addFileToProject("src/A.java", text)
        val summary =
            CodeContext(
                ContextScopeKind.SUMMARY,
                "Diff summary of A.java",
                "src/A.java",
                null,
                null,
                SourceSide.AFTER,
                "Updated `src/A.java:2` to run the task.",
            )
        val allCandidates = candidates + summary
        var navigated = 0
        val data = ContextData().put(ContextKeys.VIRTUAL_FILE, myFixture.findFileInTempDir("src/A.java"))
        val picker =
            buildContextPicker(
                project,
                allCandidates,
                defaultScopeIndex(allCandidates),
                ContextOrigin.EDITOR,
                data,
                null,
                testRootDisposable,
                onNavigate = { navigated++ },
            ) { _, _ -> }
        assertFalse(picker.isShowingSummaryPreview)

        picker.selectScope(allCandidates.lastIndex)
        assertTrue(picker.isShowingSummaryPreview)
        assertEquals(summary.text, picker.summaryPreview.markdown)
        val actionIds = picker.listedActions.map { it.id }.toSet()
        assertTrue("copy.markdown" in actionIds)
        assertTrue("ask.chat" in actionIds)
        assertFalse("open.editor" in actionIds)
        assertFalse("explore.summarizeFileDiff" in actionIds)

        if (!picker.summaryPreview.isDisplayable) picker.summaryPreview.addNotify()
        try {
            PlatformTestUtil.waitWithEventsDispatching("Summary preview should resolve file link", {
                picker.summaryPreview.renderedLinks.any { it.kind == ReportTargetKind.FILE && "src/A.java" in it.candidates }
            }, 10)
            val link = picker.summaryPreview.renderedLinks.first { it.kind == ReportTargetKind.FILE && "src/A.java" in it.candidates }
            picker.summaryPreview.activateLink(link)
            assertEquals(1, navigated)
        } finally {
            if (picker.summaryPreview.isDisplayable) picker.summaryPreview.removeNotify()
        }

        picker.selectScope(0)
        assertFalse(picker.isShowingSummaryPreview)
        assertEquals(candidates[0].text, picker.preview.document.text)
    }
}
