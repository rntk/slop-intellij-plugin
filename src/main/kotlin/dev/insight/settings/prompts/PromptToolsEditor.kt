package dev.insight.settings.prompts

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.CheckBoxList
import com.intellij.ui.ScrollPaneFactory
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptTool
import dev.insight.ui.accessibleAs
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel

/** The tools of [pipeline]: a checklist, and the description of the selected one. [onEdit] runs after every change made here. */
internal class PromptToolsEditor(
    private val model: PromptSettingsModel,
    pipeline: PromptPipeline,
    private val parent: Disposable,
    private val onEdit: () -> Unit,
) {
    private val fields = pipeline.tools.map { ToolField(pipeline, it) }
    val list = ToolList()
    private val detail = JPanel(BorderLayout()).apply { isOpaque = false }
    private var detailDisposable: Disposable? = null

    /** The editor of the selected tool. */
    var selected: PromptFieldEditor? = null
        private set

    val component: JComponent =
        JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
            isOpaque = false
            val scroll = ScrollPaneFactory.createScrollPane(list)
            // A page of its own would be too much for a list: it scrolls when it is longer than the selected tool.
            scroll.preferredSize = Dimension(JBUI.scale(LIST_WIDTH), JBUI.scale(LIST_HEIGHT))
            add(scroll, BorderLayout.WEST)
            add(detail)
        }

    init {
        list.accessibleAs(InsightBundle.message("settings.prompts.tools"))
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        fields.forEach { list.addItem(it.tool, it.tool.name, model.isEnabled(it)) }
        list.setCheckBoxListListener { index, enabled ->
            model.setEnabled(fields[index], enabled)
            refresh()
            onEdit()
        }
        list.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
        list.selectedIndex = 0
    }

    fun refresh() {
        fields.forEach { if (list.isItemSelected(it.tool) != model.isEnabled(it)) list.setItemSelected(it.tool, model.isEnabled(it)) }
        list.repaint()
        selected?.refresh()
    }

    private fun showSelected() {
        val field = fields.getOrNull(list.selectedIndex) ?: return
        if (field == selected?.field) return
        detailDisposable?.let(Disposer::dispose)
        val disposable = Disposer.newDisposable(parent, "Prompt tool editor").also { detailDisposable = it }
        val note = if (field.tool.required) InsightBundle.message("settings.prompts.tool.required.note") else ""
        val editor =
            PromptFieldEditor(model, field, listOf(note, InsightBundle.message("settings.prompts.tool.description")), null, disposable) {
                refresh()
                onEdit()
            }
        selected = editor
        detail.removeAll()
        detail.add(editor.component)
        detail.revalidate()
        detail.repaint()
    }

    internal inner class ToolList : CheckBoxList<PromptTool>() {
        public override fun isEnabled(index: Int): Boolean = fields.getOrNull(index)?.tool?.required != true

        override fun getSecondaryText(index: Int): String? {
            val field = fields.getOrNull(index) ?: return null
            return listOfNotNull(
                InsightBundle.message("settings.prompts.tool.required").takeIf { field.tool.required },
                InsightBundle.message("settings.prompts.tool.customized").takeIf { this@PromptToolsEditor.model.isTextCustomized(field) },
            ).joinToString(", ").ifEmpty { null }
        }
    }

    private companion object {
        const val LIST_WIDTH = 210
        const val LIST_HEIGHT = 170
    }
}
