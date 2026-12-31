package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.insight.review.safety.checks.SafetyPreset
import dev.insight.review.safety.checks.SafetyPresetKind
import dev.insight.review.safety.checks.SafetyPresetSettings
import dev.insight.ui.accessibleAs
import dev.insight.ui.labelListCellRenderer
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.Action
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.text.JTextComponent

/**
 * A "Presets" button whose menu inserts a preset of [kind] into [target], saves the text of [target] as a new one, and
 * manages the user's own. [parent] owns the dialogs.
 */
internal fun safetyPresetButton(
    kind: SafetyPresetKind,
    target: JTextComponent,
    parent: JComponent,
): JComponent =
    PillButton(
        "Presets",
        name = "safety-presets-${kind.name.lowercase()}",
        tooltip = "Insert a saved text at the caret, or save this one",
        icon = AllIcons.General.ArrowDown,
    ).apply {
        horizontalTextPosition = SwingConstants.LEADING
        accessibleAs("Presets")
        addActionListener { safetyPresetMenu(kind, target, parent).show(this, 0, height) }
    }

/** Built each time it opens, so presets saved on another page are in it. */
internal fun safetyPresetMenu(
    kind: SafetyPresetKind,
    target: JTextComponent,
    parent: JComponent,
): JPopupMenu {
    val settings = SafetyPresetSettings.getInstance()
    val (builtIn, own) = settings.presets(kind).partition { settings.isBuiltIn(it.id) }

    fun JPopupMenu.addPresets(presets: List<SafetyPreset>) =
        presets.forEach { preset ->
            add(
                plainMenuItem(preset.name) { insertPresetText(target, preset.text) }.apply {
                    toolTipText = plainTooltip(preset.text)
                    isEnabled = target.isEnabled && target.isEditable
                },
            )
        }
    return JPopupMenu().apply {
        name = "safety-presets-menu"
        addPresets(builtIn)
        if (own.isNotEmpty()) addSeparator()
        addPresets(own)
        addSeparator()
        add(
            plainMenuItem("Save as preset…") { savePreset(kind, target, parent) }.apply {
                name = "safety-preset-save"
                isEnabled = target.text.isNotBlank()
            },
        )
        add(
            plainMenuItem("Manage presets…") { SafetyPresetsDialog(kind, parent).show() }.apply {
                name = "safety-preset-manage"
                isEnabled = own.isNotEmpty()
                if (own.isEmpty()) toolTipText = "You have not saved any presets yet"
            },
        )
    }
}

/** Inserts [text] at the caret on lines of its own, so that a question never joins the one the caret is in. */
internal fun insertPresetText(
    target: JTextComponent,
    text: String,
) {
    val current = target.text
    val caret = target.caretPosition.coerceIn(0, current.length)
    val before = if (caret > 0 && current[caret - 1] != '\n') "\n" else ""
    val after = if (caret < current.length && current[caret] != '\n') "\n" else ""
    target.document.insertString(caret, before + text + after, null)
    target.caretPosition = caret + before.length + text.length
    target.requestFocusInWindow()
}

private fun savePreset(
    kind: SafetyPresetKind,
    target: JTextComponent,
    parent: JComponent,
) {
    val text = target.text
    val name =
        Messages.showInputDialog(parent, "Preset name:", "Save as Preset", null, "", presetNameValidator(text)) ?: return
    if (SafetyPresetSettings.getInstance().problem(name, text) == null) SafetyPresetSettings.getInstance().add(name, kind, text)
}

private fun presetNameValidator(
    text: String,
    id: String? = null,
) = object : InputValidatorEx {
    override fun getErrorText(name: String): String? = SafetyPresetSettings.getInstance().problem(name, text, id)

    override fun checkInput(name: String): Boolean = getErrorText(name) == null

    override fun canClose(name: String): Boolean = checkInput(name)
}

/** Renames and deletes the user's own presets of one kind. Changes apply at once. */
private class SafetyPresetsDialog(
    private val kind: SafetyPresetKind,
    parent: JComponent,
) : DialogWrapper(parent, false) {
    private val settings = SafetyPresetSettings.getInstance()
    private val model = DefaultListModel<SafetyPreset>()
    private val list =
        JBList(model).apply {
            name = "safety-preset-list"
            accessibleAs("Your presets")
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = labelListCellRenderer { it.name }
            emptyText.text = "No presets of your own"
            addListSelectionListener { updateButtons() }
        }
    private val renameButton = JButton("Rename…").apply { addActionListener { rename() } }
    private val deleteButton = JButton("Delete").apply { addActionListener { delete() } }

    init {
        title = "Manage Presets"
        reload(0)
        init()
    }

    override fun createCenterPanel(): JComponent =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            preferredSize = JBUI.size(360, 240)
            add(JBScrollPane(list), BorderLayout.CENTER)
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                    add(renameButton)
                    add(deleteButton)
                },
                BorderLayout.SOUTH,
            )
        }

    override fun getPreferredFocusedComponent(): JComponent = list

    override fun createActions(): Array<Action> = arrayOf(okAction.apply { putValue(Action.NAME, "Close") })

    private fun reload(select: Int) {
        model.clear()
        settings.presets(kind).filterNot { settings.isBuiltIn(it.id) }.forEach(model::addElement)
        if (model.size > 0) list.selectedIndex = select.coerceIn(0, model.size - 1)
        updateButtons()
    }

    private fun updateButtons() {
        renameButton.isEnabled = list.selectedValue != null
        deleteButton.isEnabled = list.selectedValue != null
    }

    private fun rename() {
        val preset = list.selectedValue ?: return
        val validator = presetNameValidator(preset.text, preset.id)
        val name = Messages.showInputDialog(list, "Preset name:", "Rename Preset", null, preset.name, validator) ?: return
        if (validator.checkInput(name)) settings.rename(preset.id, name)
        reload(list.selectedIndex)
    }

    private fun delete() {
        val preset = list.selectedValue ?: return
        val message = "Delete \"${StringUtil.escapeXmlEntities(preset.name)}\"? This cannot be undone."
        if (!MessageDialogBuilder
                .yesNo("Delete Preset", message)
                .yesText("Delete")
                .noText("Cancel")
                .ask(list)
        ) {
            return
        }
        settings.delete(preset.id)
        reload(list.selectedIndex)
    }
}

/** A menu item that never reads [text] as HTML. The property only works when it is set before the text. */
internal fun plainMenuItem(
    text: String,
    action: () -> Unit,
): JMenuItem =
    JMenuItem().apply {
        putClientProperty("html.disable", true)
        this.text = text
        addActionListener { action() }
    }

/** A tooltip that shows [text] literally: Swing reads a tooltip that starts with `<html>` as markup. */
internal fun plainTooltip(text: String): String =
    "<html>" + StringUtil.escapeXmlEntities(StringUtil.shortenTextWithEllipsis(text, 600, 0)).replace("\n", "<br>") + "</html>"
