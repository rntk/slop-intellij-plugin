package dev.insight.callgraph

import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.util.ui.UIUtil
import dev.insight.graph.hierarchy
import dev.insight.ui.firstItem
import dev.insight.ui.restoredFocus
import java.awt.Component
import java.awt.Container
import java.awt.Point
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JViewport

class SourceCallChainPanelPlatformTest : LightJavaCodeInsightFixtureTestCase() {
    private fun result() =
        myFixture
            .configureByText(
                "Chain.java",
                """
                class Chain {
                    void a() { b(); }
                    void b() { sta<caret>rt(); }
                    void start() { c(); d(); e(); f(); }
                    void c() {}
                    void d() {}
                    void e() {}
                    void f() {}
                }
                """.trimIndent() + "\n",
            ).let { ProjectGraphAnalyzer.build(project) }

    private fun chainFile(): SourceCallChainFile {
        val result = result()
        val start = result.graph.nodes.first { it.name.startsWith("start") }
        return SourceCallChainFile(result, result.graph.hierarchy().sourceCallChain(start.id), "start")
    }

    private fun SourceCallChainPanel.labels() = UIUtil.findComponentsOfType(this, JLabel::class.java).map { it.text.orEmpty() }

    private fun SourceCallChainPanel.buttons(text: String) =
        UIUtil.findComponentsOfType(this, JButton::class.java).filter { it.text.startsWith(text) }

    private fun SourceCallChainPanel.titles() = labels().filter { " · " in it && it.first().isDigit() }

    fun testColumnsShowNeighboursAndGrowAndShrinkOnRequest() {
        val file = chainFile()
        val editorsBefore = EditorFactory.getInstance().allEditors.size
        val panel = SourceCallChainPanel(project, file, file.acquire())
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "No source editor",
                { EditorFactory.getInstance().allEditors.size > editorsBefore },
                30,
            )
            assertEquals(6, panel.titles().size)
            assertTrue(panel.titles()[2], panel.titles()[2].startsWith("3. start") && panel.titles()[2].endsWith("selected"))
            assertEquals(6, panel.choice.itemCount)
            assertEquals(2, panel.choice.selectedIndex)

            panel.buttons("Next").single().doClick()
            assertEquals(3, panel.choice.selectedIndex)
            panel.buttons("Previous").single().doClick()
            assertEquals(2, panel.choice.selectedIndex)
            panel.buttons("Calls → 4. c").single().doClick()
            assertEquals(3, panel.choice.selectedIndex)

            panel.buttons("+ Show 1 more called functions").single().doClick()
            assertEquals(7, panel.titles().size)
            assertTrue(panel.buttons("+ Show").isEmpty())

            panel.buttons("Close").last().doClick()
            assertEquals(6, panel.titles().size)
        } finally {
            panel.dispose()
            file.release(project)
        }
        assertEquals(editorsBefore, EditorFactory.getInstance().allEditors.size)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertNull(file.content)
        assertFalse(file.isValid)
    }

    fun testTheProviderOpensOnlyLiveChainFiles() {
        val provider = SourceCallChainEditorProvider()
        val file = chainFile()
        assertTrue(provider.accept(project, file))
        assertFalse(provider.accept(project, myFixture.file.virtualFile))
        val editor = provider.createEditor(project, file)
        assertEquals("Side by Side", editor.name)
        assertSame(file, editor.file)
        assertTrue(editor.isValid)
        assertFalse(editor.isModified)
        assertNotNull(editor.preferredFocusedComponent)
        Disposer.dispose(editor)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertFalse(provider.accept(project, file))
    }

    fun testSideBySideOpensTheSymbolAtTheCaret() {
        result()
        val action = OpenSideBySideAction()
        val context =
            SimpleDataContext
                .builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.PSI_FILE, myFixture.file)
                .add(CommonDataKeys.EDITOR, myFixture.editor)
                .add(CommonDataKeys.CARET, myFixture.editor.caretModel.primaryCaret)
                .build()
        val event = TestActionEvent.createTestEvent(action, context)
        action.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)
        action.actionPerformed(event)
        val editors = FileEditorManager.getInstance(project)
        PlatformTestUtil.waitWithEventsDispatching(
            "Tab not opened",
            { editors.openFiles.any { it is SourceCallChainFile } },
            30,
        )
        val opened = editors.openFiles.filterIsInstance<SourceCallChainFile>().single()
        assertTrue(opened.rootName, opened.rootName.startsWith("start"))
        editors.closeFile(opened)

        val none = TestActionEvent.createTestEvent(action, SimpleDataContext.getProjectContext(project))
        action.update(none)
        assertFalse(none.presentation.isEnabledAndVisible)
    }

    fun testFocusFollowsTheSelectedFunctionAndLeavesAClosedColumn() {
        val file = chainFile()
        val before = EditorFactory.getInstance().allEditors.toSet()
        val panel = SourceCallChainPanel(project, file, file.acquire())
        try {
            fun viewers() = EditorFactory.getInstance().allEditors.filter { it !in before }

            fun focused(): JComponent {
                PlatformTestUtil.waitWithEventsDispatching("The selected column has no source", { panel.firstItem() != null }, 10)
                return panel.firstItem()!!
            }
            val start = focused()
            assertTrue(viewers().any { it.contentComponent === start })

            panel.buttons("Next").single().doClick()
            val next = focused()
            assertNotSame(start, next)

            panel.buttons("Close")[panel.choice.selectedIndex].doClick()
            val after = focused()
            assertFalse("The closed column's editor is released", viewers().any { it.contentComponent === next })
            assertNotSame(next, after)
            assertSame(after, restoredFocus(panel, next))
        } finally {
            panel.dispose()
            file.release(project)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    fun testAColumnLoadedAgainKeepsItsScrollPosition() {
        val file = chainFile()
        val document = myFixture.editor.document
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(document.textLength, "// tail\n".repeat(500)) }
        val before = EditorFactory.getInstance().allEditors.toSet()
        val panel = SourceCallChainPanel(project, file, file.acquire())
        try {
            panel.setSize(700, 800)
            layout(panel)
            panel.choice.selectedIndex = 0
            layout(panel)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

            fun firstViewer() = EditorFactory.getInstance().allEditors.single { it !in before && it.contentComponent === panel.firstItem() }
            val original = firstViewer()
            original.scrollingModel.disableAnimation()
            original.scrollingModel.scrollVertically(2000)
            val saved = original.scrollingModel.verticalScrollOffset
            assertTrue("$saved", saved > 1000)

            val viewport =
                generateSequence<Component>(original.component) { it.parent }.filterIsInstance<JViewport>().first()
            viewport.viewPosition = Point(viewport.view.width - viewport.width, 0)
            assertTrue(original.isDisposed)
            viewport.viewPosition = Point(0, 0)
            layout(panel)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(saved, firstViewer().scrollingModel.verticalScrollOffset)
        } finally {
            panel.dispose()
            file.release(project)
        }
        assertEquals(before, EditorFactory.getInstance().allEditors.toSet())
    }

    private fun layout(component: Component) {
        if (component is Container) {
            component.doLayout()
            component.components.forEach(::layout)
        }
    }
}
