package dev.insight.settings.prompts

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.ui.WindowWrapper
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.InlineBanner
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.prompts.PromptProblem
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable
import dev.insight.ui.accessibleAs
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Edits the text of [field] in [model]: title, explanations, editor, notices, and placeholders. [onEdit] runs after every
 * change made here. The editor is released with [parent].
 */
internal class PromptFieldEditor(
    private val model: PromptSettingsModel,
    val field: PromptField,
    notes: List<String>,
    sharedNote: String?,
    parent: Disposable,
    private val onEdit: () -> Unit,
) {
    private val part = (field as? PartField)?.part
    val editor = PromptTextField(model.text(field), part?.variables?.mapTo(HashSet()) { it.name }, parent)
    private val customized = JBLabel(InsightBundle.message("settings.prompts.customized"), UIUtil.ComponentStyle.SMALL)
    private val compare = link("settings.prompts.compare", ::showDiff)
    val reset = link("settings.prompts.reset", ::resetField)

    /** Holds the notices, which change while the user types. */
    private val notices = WrappingColumn(6)
    private var shownNotices: Notices? = null

    /** True while the editor is filled from the model. */
    private var loading = false

    val component: JComponent =
        WrappingColumn(6).apply {
            add(header())
            notes.filter { it.isNotBlank() }.forEach { add(wrappingText(it)) }
            // More prominent than the notes, as an edit reaches further than the page shows.
            sharedNote?.let { note -> add(wrappingText(note).apply { foreground = UIUtil.getLabelForeground() }) }
            add(editor)
            add(notices)
            part?.variables?.takeIf { it.isNotEmpty() }?.let { add(variables(it)) }
        }

    init {
        editor.accessibleAs(field.title, (notes + listOfNotNull(sharedNote)).joinToString(" "))
        editor.addDocumentListener(
            object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    if (loading) return
                    model.setText(field, editor.text)
                    refresh()
                    onEdit()
                }
            },
        )
        refresh()
    }

    /** Shows the current draft, which may have been changed elsewhere on the page. */
    fun refresh() {
        val text = model.text(field)
        if (editor.text != text) {
            loading = true
            try {
                editor.text = text
            } finally {
                loading = false
            }
        }
        val edited = model.isCustomized(field)
        customized.isVisible = edited
        reset.isVisible = edited
        compare.isVisible = model.isTextCustomized(field)
        showNotices(Notices(model.problems(field), model.isStoredText(field), model.defaultChanged(field)))
    }

    private fun resetField() {
        model.reset(field)
        refresh()
        onEdit()
        editor.requestFocusInWindow()
    }

    private fun header(): JComponent =
        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            val title =
                JBLabel(field.title).apply {
                    font = JBFont.label().asBold()
                    labelFor = editor
                }
            add(row(title, *listOfNotNull(part?.let { JBLabel(roleLabel(it.role), UIUtil.ComponentStyle.SMALL).gray() }).toTypedArray()))
            add(row(customized.gray(), compare, reset), BorderLayout.EAST)
        }

    private fun variables(variables: List<PromptVariable>): JComponent =
        WrappingColumn(2).apply {
            add(wrappingText(InsightBundle.message("settings.prompts.variables")))
            for (variable in variables) {
                val placeholder = "{{${variable.name}}}"
                add(
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        val insert = ActionLink(placeholder) { editor.insert(placeholder) }
                        val action = InsightBundle.message("settings.prompts.insert.accessible", variable.name)
                        insert.accessibleAs(action, variable.description)
                        add(insert, BorderLayout.WEST)
                        val key = if (variable.required) "settings.prompts.variable.required" else "settings.prompts.variable.optional"
                        add(wrappingText(InsightBundle.message(key, variable.description)))
                    },
                )
            }
        }

    private fun showNotices(state: Notices) {
        if (state == shownNotices) return
        shownNotices = state
        notices.removeAll()
        if (state.problems.isNotEmpty()) {
            val key = if (state.stored) "settings.prompts.invalid.stored" else "settings.prompts.invalid.edit"
            val message = InsightBundle.message(key, state.problems.joinToString("; ") { it.message })
            notices.add(InlineBanner(message, EditorNotificationPanel.Status.Error).showCloseButton(false))
        }
        if (state.defaultChanged) {
            notices.add(
                InlineBanner(InsightBundle.message("settings.prompts.default.changed"), EditorNotificationPanel.Status.Warning)
                    .showCloseButton(false)
                    .addAction(InsightBundle.message("settings.prompts.compare")) { showDiff() }
                    .addAction(InsightBundle.message("settings.prompts.keep.mine")) {
                        model.acceptDefault(field)
                        refresh()
                        onEdit()
                    },
            )
        }
        notices.isVisible = notices.componentCount > 0
        component.revalidate()
        component.repaint()
    }

    private fun showDiff() {
        val contents = DiffContentFactory.getInstance()
        DiffManager.getInstance().showDiff(
            null,
            SimpleDiffRequest(
                InsightBundle.message("settings.prompts.diff.title", field.title),
                contents.create(field.default),
                contents.create(model.text(field)),
                InsightBundle.message("settings.prompts.diff.default"),
                InsightBundle.message("settings.prompts.diff.edited"),
            ),
            DiffDialogHints(WindowWrapper.Mode.MODAL, component),
        )
    }

    private fun link(
        key: String,
        action: () -> Unit,
    ) = ActionLink(InsightBundle.message(key)) { action() }.apply {
        accessibleAs(InsightBundle.message("settings.prompts.action.accessible", text, field.title))
    }

    private data class Notices(
        val problems: List<PromptProblem>,
        val stored: Boolean,
        val defaultChanged: Boolean,
    )
}

internal fun JBLabel.gray(): JBLabel = apply { foreground = UIUtil.getContextHelpForeground() }

internal fun row(vararg components: JComponent): JPanel =
    JPanel(HorizontalLayout(JBUI.scale(8))).apply {
        isOpaque = false
        components.forEach(::add)
    }

private fun roleLabel(role: PromptRole): String =
    InsightBundle.message(
        when (role) {
            PromptRole.SYSTEM -> "settings.prompts.role.system"
            PromptRole.USER -> "settings.prompts.role.user"
            PromptRole.STATE -> "settings.prompts.role.state"
            PromptRole.QUESTION -> "settings.prompts.role.question"
            PromptRole.CRITERION -> "settings.prompts.role.criterion"
        },
    )
