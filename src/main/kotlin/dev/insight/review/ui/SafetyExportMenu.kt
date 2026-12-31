package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.review.safety.SafetyExportContext
import dev.insight.review.safety.SafetyExportFormat
import dev.insight.review.safety.TriagedFinding
import dev.insight.review.safety.formatSafetyExport
import dev.insight.ui.chooseExportFile
import dev.insight.ui.copyText
import dev.insight.ui.notifyWorkbench
import dev.insight.ui.writeExportFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JCheckBoxMenuItem
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

private val EXPORT_LOG = logger<SafetyFindingsPage>()
private const val EXPORT_TITLE = "Safety export"

/** Copies or saves findings in every [SafetyExportFormat]. Text is formatted off the EDT. */
internal class SafetyExportMenu(
    private val project: Project,
    private val scope: CoroutineScope,
    /** What to export, read when an item is chosen. */
    private val items: () -> List<TriagedFinding>,
    private val scopeText: () -> String,
    private val context: (List<TriagedFinding>, includeSecrets: Boolean) -> SafetyExportContext,
) {
    /** Chosen for one export only: a tick from last week must not put secrets on the clipboard. */
    private var includeSecrets = false

    fun build(): JPopupMenu =
        JPopupMenu().apply {
            name = "safety-export-menu"
            add(JMenuItem(scopeText()).apply { isEnabled = false })
            addSeparator()
            for (format in SafetyExportFormat.entries) {
                add(
                    JMenuItem("Copy as ${format.label}", AllIcons.Actions.Copy).apply {
                        name = "safety-copy-${format.name}"
                        addActionListener { copy(format) }
                    },
                )
            }
            addSeparator()
            for (format in SafetyExportFormat.entries) {
                add(
                    JMenuItem("Save as ${format.label}…", AllIcons.Actions.MenuSaveall).apply {
                        name = "safety-save-${format.name}"
                        addActionListener { save(format) }
                    },
                )
            }
            addSeparator()
            add(
                JCheckBoxMenuItem("Include secrets in the next export", includeSecrets).apply {
                    name = "safety-export-secrets"
                    toolTipText = "Otherwise long tokens of secret findings are masked"
                    // Where the look and feel supports it, the menu stays open to choose the format next.
                    putClientProperty("CheckBoxMenuItem.doNotCloseOnMouseClick", true)
                    addActionListener { includeSecrets = isSelected }
                },
            )
        }

    private fun copy(format: SafetyExportFormat) {
        val chosen = items()
        format(format, chosen) { text ->
            copyText(text)
            notifyWorkbench(project, EXPORT_TITLE, "Copied ${pluralCount(chosen.size, "finding")} as ${format.label}.")
        }
    }

    private fun save(format: SafetyExportFormat) {
        val chosen = items()
        val target =
            chooseExportFile(project, "Export Safety Findings", "Save as ${format.label}", format.extension, format.defaultFileName)
                ?: return
        format(format, chosen) { text ->
            val saved = "Saved ${pluralCount(chosen.size, "finding")} to ${target.fileName}."
            writeExportFile(project, EXPORT_LOG, EXPORT_TITLE, target, text, saved)
        }
    }

    private fun format(
        format: SafetyExportFormat,
        chosen: List<TriagedFinding>,
        done: (String) -> Unit,
    ) {
        val exported = context(chosen, includeSecrets)
        includeSecrets = false
        scope.launch {
            runCatchingReported(EXPORT_LOG, "Could not format the safety export") {
                withContext(Dispatchers.Default) { formatSafetyExport(chosen, format, exported) }
            }.onSuccess(done).onFailure {
                notifyWorkbench(project, EXPORT_TITLE, "Could not export: ${describeFailure(it)}", NotificationType.ERROR)
            }
        }
    }
}
