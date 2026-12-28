package dev.insight.settings.prompts

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.InlineBanner
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.core.describeFailure
import dev.insight.prompts.PromptBlock
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.Prompts
import dev.insight.ui.accessibleAs
import dev.insight.ui.copyText
import dev.insight.ui.editorCodeFont
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.text.DefaultCaret

/** The sample request of [pipeline] with the texts of a draft, computed in the background after each [update]. */
internal class PromptPreviewPanel(
    private val pipeline: PromptPipeline,
    parent: Disposable,
) {
    private val scope = uiCoroutineScope(null).also { scope -> Disposer.register(parent) { scope.cancel() } }
    private var job: Job? = null

    /** What is shown now; null before the first result and after a failure. */
    var blocks: List<PromptBlock>? = null
        private set
    private var areas = emptyList<JBTextArea>()
    private var sizes = emptyList<JBLabel>()
    private val totalSize = JBLabel().gray()
    private val copyAll = ActionLink(InsightBundle.message("settings.prompts.preview.copy.all")) { blocks?.let { copyText(asText(it)) } }
    private val defaultsNote = wrappingText("")
    private val content = WrappingColumn(6).apply { border = JBUI.Borders.empty(2, 0, 8, 12) }

    val component: JComponent =
        JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            border = JBUI.Borders.empty(8, 12, 0, 0)
            val title = JBLabel(InsightBundle.message("settings.prompts.preview")).apply { font = JBFont.label().asBold() }
            add(
                WrappingColumn(2).apply {
                    add(
                        JPanel(BorderLayout()).apply {
                            border = JBUI.Borders.emptyRight(12)
                            isOpaque = false
                            add(row(title, totalSize))
                            add(copyAll, BorderLayout.EAST)
                        },
                    )
                    add(defaultsNote)
                },
                BorderLayout.NORTH,
            )
            add(ScrollPaneFactory.createScrollPane(content, true))
        }

    init {
        copyAll.isVisible = false
        defaultsNote.isVisible = false
    }

    /** Recomputes the preview for [draft], in which the texts of [invalid] fields are not used. */
    fun update(
        draft: PromptCustomization,
        invalid: List<PromptField>,
        delayMillis: Long = UPDATE_DELAY_MILLIS,
    ) {
        defaultsNote.isVisible = invalid.isNotEmpty()
        defaultsNote.text = InsightBundle.message("settings.prompts.preview.uses.default", invalid.joinToString { it.title })
        // Cancelling on the EDT also discards a result that is ready but not shown yet.
        job?.cancel()
        // The result only changes Swing components, so it may arrive in any dialog, including one that is not open yet.
        job =
            scope.launch(ModalityState.any().asContextElement()) {
                delay(delayMillis)
                val result = withContext(Dispatchers.Default) { compute(draft) }
                result.fold(::show, ::showFailure)
            }
    }

    private fun compute(draft: PromptCustomization): Result<List<PromptBlock>> =
        try {
            val prompts = Prompts(draft)
            Result.success(pipeline.preview(prompts).blocks + listOfNotNull(pipeline.toolsPreview(prompts)))
        } catch (e: Throwable) {
            // Failed object initializers are Errors.
            if (e is ControlFlowException || e is CancellationException || e is VirtualMachineError) throw e
            LOG.warn("Could not preview ${pipeline.id}", e)
            Result.failure(e)
        }

    private fun show(new: List<PromptBlock>) {
        val old = blocks
        blocks = new
        copyAll.isVisible = new.isNotEmpty()
        totalSize.text = InsightBundle.message("settings.prompts.preview.size", new.sumOf { it.text.length })
        if (old != null && old.map { it.label } == new.map { it.label }) {
            // Keeps the scroll position while the user types.
            areas.zip(new).forEach { (area, block) -> if (area.text != block.text) area.text = block.text }
            refreshSizes(new)
        } else {
            rebuild(new)
        }
        content.revalidate()
        content.repaint()
    }

    private fun refreshSizes(blocks: List<PromptBlock>) =
        sizes.zip(blocks).forEach { (label, block) ->
            label.text = InsightBundle.message("settings.prompts.preview.size", block.text.length)
        }

    private fun rebuild(blocks: List<PromptBlock>) {
        content.removeAll()
        sizes = blocks.map { JBLabel().gray() }
        refreshSizes(blocks)
        areas = blocks.map(::area)
        blocks.forEachIndexed { index, block ->
            content.add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(row(JBLabel(block.label), sizes[index]))
                    val copy = ActionLink(InsightBundle.message("settings.prompts.preview.copy")) { copyText(areas[index].text) }
                    copy.accessibleAs(InsightBundle.message("settings.prompts.action.accessible", copy.text, block.label))
                    add(copy, BorderLayout.EAST)
                },
            )
            content.add(areas[index])
        }
    }

    private fun area(block: PromptBlock) =
        JBTextArea(block.text).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            font = editorCodeFont()
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border()), JBUI.Borders.empty(6))
            (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
            accessibleAs(block.label)
        }

    private fun showFailure(failure: Throwable) {
        blocks = null
        areas = emptyList()
        copyAll.isVisible = false
        totalSize.text = ""
        content.removeAll()
        val message = InsightBundle.message("settings.prompts.preview.failed", describeFailure(failure))
        content.add(InlineBanner(message, EditorNotificationPanel.Status.Error).showCloseButton(false))
        content.revalidate()
        content.repaint()
    }

    private fun asText(blocks: List<PromptBlock>) = blocks.joinToString("\n\n") { "${it.label}:\n${it.text}" }

    companion object {
        private const val UPDATE_DELAY_MILLIS = 250L
        private val LOG = logger<PromptPreviewPanel>()
    }
}
