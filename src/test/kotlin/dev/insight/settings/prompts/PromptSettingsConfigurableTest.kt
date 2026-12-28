package dev.insight.settings.prompts

import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.prompts.PromptBlock
import dev.insight.prompts.PromptCatalog
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptOverride
import dev.insight.prompts.PromptPreview
import dev.insight.settings.PromptSettings
import dev.insight.settings.configuredPrompts
import dev.insight.testing.descendants
import java.awt.Container
import javax.swing.JTextArea

@Suppress("ktlint:standard:function-naming")
class PromptSettingsConfigurableTest : BasePlatformTestCase() {
    private val settings get() = PromptSettings.getInstance()
    private lateinit var editorsBefore: List<Editor>
    private val opened = mutableListOf<PromptSettingsConfigurable>()

    override fun setUp() {
        super.setUp()
        editorsBefore = EditorFactory.getInstance().allEditors.toList()
    }

    override fun tearDown() {
        try {
            opened.forEach { it.disposeUIResources() }
            settings.update { PromptCustomization.EMPTY }
            TestDialogManager.setTestDialog(TestDialog.DEFAULT)
            // Text fields release their editors in a later event.
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals("Leaked editors", editorsBefore, EditorFactory.getInstance().allEditors.toList())
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun open(catalog: PromptCatalog = SamplePrompts.CATALOG): PromptSettingsPanel {
        val configurable = PromptSettingsConfigurable { catalog }.also { opened += it }
        val component = configurable.createComponent()
        configurable.reset()
        component.setSize(1000, 700)
        layOut(component)
        assertFalse(configurable.isModified)
        return configurable.panel!!
    }

    private val page get() = opened.last()

    private fun layOut(component: Container) {
        component.doLayout()
        component.components.filterIsInstance<Container>().forEach(::layOut)
    }

    private fun PromptSettingsPanel.field(index: Int) = view!!.parts[index]

    private fun waitForPreview(
        panel: PromptSettingsPanel,
        condition: (String) -> Boolean = { true },
    ) = PlatformTestUtil.waitWithEventsDispatching(
        "No preview of ${panel.view?.pipeline}",
        {
            panel.view!!
                .preview.blocks
                ?.let { blocks -> condition(blocks.joinToString("\n") { it.text }) } == true
        },
        20,
    )

    fun `test the page is registered below the chat settings`() {
        val extension = Configurable.APPLICATION_CONFIGURABLE.extensionList.single { it.id == "dev.insight.workbench.prompts" }
        assertEquals("dev.insight.workbench.chat", extension.parentId)
        val page = extension.createConfigurable()
        assertTrue(page is PromptSettingsConfigurable)
        assertEquals("Prompts", page?.displayName)
    }

    fun `test every registered pipeline opens with its preview`() {
        val catalog = PromptCatalog.load()
        val panel = open(catalog)
        for (pipeline in catalog.pipelines) {
            panel.select(pipeline)
            val view = panel.view!!
            assertSame(pipeline, view.pipeline)
            assertEquals(pipeline.parts.map { it.default }, view.parts.map { it.editor.text })
            // Creates the editors, which a page that is not showing does without.
            view.parts.forEach { assertNotNull(it.editor.getEditor(true)) }
            assertEquals(pipeline.tools.size, view.tools?.list?.itemsCount ?: 0)
            waitForPreview(panel)
        }
        assertFalse(page.isModified)
    }

    fun `test an applied edit is used and shown again`() {
        val panel = open()
        panel.field(0).editor.text = "Edited role"
        assertTrue(page.isModified)
        assertEquals(SamplePrompts.SHARED.default, configuredPrompts().text(SamplePrompts.SHARED))
        waitForPreview(panel) { "Edited role" in it }
        page.apply()
        assertFalse(page.isModified)
        assertEquals("Edited role", configuredPrompts().text(SamplePrompts.SHARED))
        page.disposeUIResources()

        val reopened = open()
        assertEquals("Edited role", reopened.field(0).editor.text)
        reopened.field(0).reset.doClick()
        assertEquals(SamplePrompts.SHARED.default, reopened.field(0).editor.text)
        assertTrue(page.isModified)
        assertEquals("Edited role", configuredPrompts().text(SamplePrompts.SHARED))
        page.reset()
        assertEquals("Edited role", reopened.field(0).editor.text)
        assertFalse(page.isModified)
    }

    fun `test an edit can be undone`() {
        val panel = open()
        val field = panel.field(1).editor
        val original = field.text
        val editor = field.getEditor(true)!!
        editor.caretModel.moveToOffset(0)
        field.insert("{{question}}")
        assertEquals("{{question}}$original", field.text)
        assertEquals(field.text.windowed(12).count { it == "{{question}}" }, editor.markupModel.allHighlighters.size)
        assertTrue(page.isModified)
        val undo = UndoManager.getInstance(project)
        val textEditor =
            TextEditorProvider.getInstance().getTextEditor(editor)
        assertTrue(undo.isUndoAvailable(textEditor))
        undo.undo(textEditor)
        assertEquals(original, field.text)
        assertFalse(page.isModified)
    }

    fun `test invalid text blocks applying and saves nothing`() {
        val panel = open()
        panel.field(0).editor.text = "Edited role"
        panel.field(1).editor.text = "No placeholder"
        waitForPreview(panel) { "Edited role" in it && SamplePrompts.QUESTION.default in it }
        assertTrue(descendants(panel.component).any { it is JTextArea && it.isVisible && it.text.contains("defaults: Question") })
        panel.select(SamplePrompts.OTHER)
        try {
            page.apply()
            fail("Applied an invalid text")
        } catch (e: ConfigurationException) {
            assertEquals("Samples / Sample chat, Question: The placeholder {{question}} is required", e.message)
        }
        assertSame(SamplePrompts.CHAT, panel.view?.pipeline)
        assertTrue(settings.customization.isEmpty)
        assertTrue(page.isModified)
    }

    fun `test a shared text shows in both pipelines and resets for both`() {
        val panel = open()
        panel.field(0).editor.text = "Edited role"
        panel.select(SamplePrompts.OTHER)
        assertEquals("Edited role", panel.field(0).editor.text)
        assertTrue(descendants(panel.component).any { it is JTextArea && it.text.contains("Samples / Sample chat") })

        TestDialogManager.setTestDialog(TestDialog.NO)
        panel.view!!.reset.doClick()
        assertEquals("Edited role", panel.field(0).editor.text)
        TestDialogManager.setTestDialog(TestDialog.YES)
        panel.view!!.reset.doClick()
        panel.select(SamplePrompts.CHAT)
        assertEquals(SamplePrompts.SHARED.default, panel.field(0).editor.text)
        assertFalse(page.isModified)
    }

    fun `test tools can be turned off reworded and reset`() {
        val panel = open()
        val tools = panel.view!!.tools!!
        assertFalse(tools.list.isEnabled(1))
        assertEquals("Reads a file.", tools.selected!!.editor.text)
        tools.selected!!.editor.text = "Reads one file."
        page.apply()
        assertEquals("Reads one file.", configuredPrompts().tools(SamplePrompts.CHAT).description(SamplePrompts.READ))
        tools.selected!!.reset.doClick()
        assertTrue(page.isModified)
        tools.list.selectedIndex = 1
        assertEquals("Gives the answer.", tools.selected!!.editor.text)
        page.apply()
        assertTrue(settings.customization.isEmpty)
    }

    fun `test reset all asks first and keeps edits of unknown features`() {
        val stored = mapOf("gone.part" to PromptOverride("Kept", ""), "sample.shared" to PromptOverride("Mine", ""))
        settings.update { PromptCustomization(stored) }
        val panel = open()
        TestDialogManager.setTestDialog(TestDialog.NO)
        panel.resetAll.doClick()
        assertFalse(page.isModified)
        TestDialogManager.setTestDialog(TestDialog.YES)
        panel.resetAll.doClick()
        assertEquals(SamplePrompts.SHARED.default, panel.field(0).editor.text)
        assertEquals(2, settings.customization.parts.size)
        page.apply()
        assertEquals(setOf("gone.part"), settings.customization.parts.keys)
    }

    fun `test a failing preview shows a message and recovers`() {
        val pipeline =
            SamplePrompts.pipeline("sample.broken", "Broken", listOf(SamplePrompts.SHARED)) { prompts ->
                val text = prompts.text(SamplePrompts.SHARED)
                check(text != "Break") { "Sample failure" }
                PromptPreview(listOf(PromptBlock("System", text)))
            }
        val panel = open(SamplePrompts.catalog(pipeline))
        waitForPreview(panel)
        panel.field(0).editor.text = "Break"
        PlatformTestUtil.waitWithEventsDispatching("No failure", { panel.view!!.preview.blocks == null }, 20)
        panel.field(0).editor.text = "Works"
        waitForPreview(panel) { it == "Works" }
    }

    fun `test search filters the pipelines`() {
        val panel = open()
        panel.search.text = "other"
        assertSame(SamplePrompts.OTHER, panel.view?.pipeline)
        assertEquals(2, panel.tree.rowCount)
        panel.search.text = "nothing like this"
        assertEquals(0, panel.tree.rowCount)
        assertSame(SamplePrompts.OTHER, panel.view?.pipeline)
        panel.select(SamplePrompts.CHAT)
        assertSame(SamplePrompts.CHAT, panel.view?.pipeline)
    }
}
