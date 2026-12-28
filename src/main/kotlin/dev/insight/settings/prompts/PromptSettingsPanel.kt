package dev.insight.settings.prompts

import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.prompts.PromptPipeline
import dev.insight.settings.registerSettingsMnemonic
import dev.insight.ui.accessibleAs
import dev.insight.ui.moveDownTo
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/** The prompt settings page for [model]: the pipelines on the left, the selected one on the right. [parent] owns it. */
internal class PromptSettingsPanel(
    private val model: PromptSettingsModel,
    private val parent: Disposable,
) {
    val tree = PromptTree(model)
    val search =
        SearchTextField(false).apply {
            textEditor.emptyText.text = InsightBundle.message("settings.prompts.search")
            textEditor.accessibleAs(InsightBundle.message("settings.prompts.search"))
            textEditor.moveDownTo { tree }
            addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) = tree.filter(text)
                },
            )
        }
    val resetAll =
        JButton(InsightBundle.message("settings.prompts.reset.all")).apply {
            registerSettingsMnemonic()
            addActionListener { confirmResetAll() }
        }
    private val detail =
        JBPanelWithEmptyText(BorderLayout()).withEmptyText(InsightBundle.message("settings.prompts.select"))
    private var viewDisposable: Disposable? = null

    /** The selected pipeline; null when there is none. */
    var view: PromptPipelineView? = null
        private set

    val component: JComponent =
        OnePixelSplitter(false, "insight.prompt.settings.tree", 0.3f).apply {
            firstComponent =
                JPanel(BorderLayout(0, JBUI.scale(6))).apply {
                    border = JBUI.Borders.emptyRight(8)
                    add(search, BorderLayout.NORTH)
                    add(ScrollPaneFactory.createScrollPane(tree, true))
                    add(JPanel(BorderLayout()).apply { add(resetAll, BorderLayout.WEST) }, BorderLayout.SOUTH)
                }
            secondComponent = detail
        }

    init {
        tree.addTreeSelectionListener { showSelected() }
        showSelected()
        updateMarks()
    }

    fun select(pipeline: PromptPipeline) {
        if (tree.selectedPipeline == pipeline) return
        // The filter may hide it.
        if (!pipeline.matches(search.text)) search.text = ""
        tree.select(pipeline)
    }

    /** Shows the current draft after it was changed outside this page. */
    fun refresh() {
        view?.refresh()
        updateMarks()
    }

    private fun showSelected() {
        val pipeline = tree.selectedPipeline
        // Rebuilding the tree clears the selection for a moment, and a search without matches should not close the editors.
        if (pipeline == view?.pipeline || pipeline == null && tree.isSelectionEmpty && view != null) return
        viewDisposable?.let(Disposer::dispose)
        viewDisposable = null
        view = null
        detail.removeAll()
        if (pipeline != null) {
            val disposable = Disposer.newDisposable(parent, "Prompt pipeline view").also { viewDisposable = it }
            view = PromptPipelineView(model, pipeline, disposable, ::updateMarks).also { detail.add(it.component) }
        }
        detail.revalidate()
        detail.repaint()
    }

    private fun updateMarks() {
        resetAll.isEnabled = model.isAnyCustomized
        tree.marksChanged()
    }

    private fun confirmResetAll() {
        val message = InsightBundle.message("settings.prompts.reset.all.message")
        val confirmed =
            MessageDialogBuilder
                .yesNo(InsightBundle.message("settings.prompts.reset.all.title"), message)
                .yesText(InsightBundle.message("settings.prompts.reset.all.confirm"))
                .noText(InsightBundle.message("settings.prompts.cancel"))
                .asWarning()
                .ask(component)
        if (!confirmed) return
        model.resetAll()
        refresh()
    }
}
