package dev.insight.storage.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.insight.InsightBundle
import javax.swing.JComponent

/**
 * Settings | Tools | Insight Storage & Data: Insight Workbench's caches, logs, saved data and settings of this project,
 * the IDE and other projects. Its actions take effect at once, so it has nothing to apply.
 */
class StorageConfigurable internal constructor(
    private val project: Project,
    private val gateway: () -> StorageGateway,
    private val confirm: StorageConfirm,
) : Configurable {
    @Suppress("unused") // Instantiated by the platform.
    constructor(project: Project) : this(project, { IdeStorageGateway(project) }, DIALOG_STORAGE_CONFIRM)

    internal var panel: StorageDataPanel? = null
        private set

    override fun getDisplayName(): String = InsightBundle.message("configurable.insight.storage.display.name")

    override fun createComponent(): JComponent =
        (panel ?: StorageDataPanel(project, gateway(), confirm).also { panel = it }).component

    /** Scans now if the page is already showing; otherwise it scans when shown. */
    override fun reset() {
        panel?.takeIf { it.component.isShowing }?.refresh()
    }

    override fun isModified(): Boolean = false

    override fun apply() = Unit

    override fun disposeUIResources() {
        panel?.let(Disposer::dispose)
        panel = null
    }
}

/** Tools | Insight | Manage Stored Data: opens the Storage & Data settings page. */
internal class ManageStoredDataAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ShowSettingsUtil.getInstance().showSettingsDialog(project, StorageConfigurable::class.java)
    }
}
