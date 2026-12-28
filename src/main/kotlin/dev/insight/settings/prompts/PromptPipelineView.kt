package dev.insight.settings.prompts

import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.settings.registerSettingsMnemonic
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/** Everything about one pipeline: its texts and tools above a preview. [onEdit] runs after every change made here. */
internal class PromptPipelineView(
    private val model: PromptSettingsModel,
    val pipeline: PromptPipeline,
    parent: Disposable,
    private val onEdit: () -> Unit,
) {
    val parts = pipeline.parts.map { PromptFieldEditor(model, PartField(it), listOf(it.description), sharedNote(it), parent, ::edited) }
    val tools = if (pipeline.tools.isEmpty()) null else PromptToolsEditor(model, pipeline, parent, ::edited)
    val preview = PromptPreviewPanel(pipeline, parent)
    val reset =
        JButton(InsightBundle.message("settings.prompts.reset.pipeline")).apply {
            registerSettingsMnemonic()
            addActionListener { resetPipeline() }
        }

    val component: JComponent =
        JPanel(BorderLayout()).apply {
            add(header(), BorderLayout.NORTH)
            add(
                OnePixelSplitter(true, "insight.prompt.settings.preview", 0.62f).apply {
                    firstComponent = ScrollPaneFactory.createScrollPane(fields(), true)
                    secondComponent = preview.component
                },
            )
        }

    init {
        reset.isEnabled = model.isCustomized(pipeline)
        updatePreview(0)
    }

    /** Shows the current draft after it was changed outside this view. */
    fun refresh() {
        parts.forEach { it.refresh() }
        tools?.refresh()
        edited()
    }

    private fun edited() {
        reset.isEnabled = model.isCustomized(pipeline)
        updatePreview()
        onEdit()
    }

    private fun updatePreview(delayMillis: Long? = null) {
        val invalid = model.fields(pipeline).filter { model.problems(it).isNotEmpty() }
        if (delayMillis == null) preview.update(model.draft, invalid) else preview.update(model.draft, invalid, delayMillis)
    }

    private fun resetPipeline() {
        val shared = model.sharedCustomizedParts(pipeline)
        if (shared.isNotEmpty()) {
            val users = shared.flatMap { model.otherUsers(it, pipeline) }.distinct()
            val message =
                InsightBundle.message(
                    "settings.prompts.reset.shared.message",
                    shared.joinToString { it.title },
                    users.joinToString { it.fullTitle },
                )
            val confirmed =
                MessageDialogBuilder
                    .yesNo(InsightBundle.message("settings.prompts.reset.shared.title", pipeline.title), message)
                    .yesText(InsightBundle.message("settings.prompts.reset"))
                    .noText(InsightBundle.message("settings.prompts.cancel"))
                    .ask(component)
            if (!confirmed) return
        }
        model.reset(pipeline)
        refresh()
    }

    private fun header(): JComponent =
        JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
            border = JBUI.Borders.empty(0, 12, 8, 12)
            add(
                WrappingColumn(4).apply {
                    add(row(JBLabel(pipeline.title).apply { font = JBFont.h3().asBold() }, JBLabel(apiLabel(pipeline.api)).gray()))
                    add(wrappingText(pipeline.description))
                },
            )
            add(JPanel(BorderLayout()).apply { add(reset, BorderLayout.NORTH) }, BorderLayout.EAST)
        }

    private fun fields(): JComponent =
        WrappingColumn(16).apply {
            border = JBUI.Borders.empty(4, 12, 12, 12)
            parts.forEach { add(it.component) }
            if (tools != null) {
                add(TitledSeparator(InsightBundle.message("settings.prompts.tools")))
                add(tools.component)
            } else if (pipeline.api == PromptApi.LLM) {
                add(wrappingText(InsightBundle.message("settings.prompts.tools.none")))
            }
        }

    private fun sharedNote(part: PromptPart): String? =
        model.otherUsers(part, pipeline).takeIf { it.isNotEmpty() }?.let { others ->
            InsightBundle.message("settings.prompts.shared", others.joinToString { it.fullTitle })
        }
}

internal fun apiLabel(api: PromptApi): String =
    InsightBundle.message(
        when (api) {
            PromptApi.LLM -> "settings.prompts.api.llm"
            PromptApi.DECISIONS -> "settings.prompts.api.decisions"
        },
    )
