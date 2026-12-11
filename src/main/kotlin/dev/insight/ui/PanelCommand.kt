package dev.insight.ui

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import java.awt.Component

/** A one-off popup menu entry; [text] is shown literally, so file and session names keep their underscores. */
internal fun popupAction(
    text: String,
    description: String? = null,
    enabled: Boolean = true,
    perform: () -> Unit,
): AnAction =
    object : DumbAwareAction() {
        init {
            templatePresentation.setText(text, false)
            templatePresentation.description = description
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = enabled
        }

        override fun actionPerformed(e: AnActionEvent) = perform()
    }

/** Shows [group] as a platform action popup menu at [x], [y] in [component]. */
internal fun showActionPopup(
    place: String,
    group: ActionGroup,
    component: Component,
    x: Int,
    y: Int,
) {
    ActionManager
        .getInstance()
        .createActionPopupMenu(place, group)
        .component
        .show(component, x, y)
}
