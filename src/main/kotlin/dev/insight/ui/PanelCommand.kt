package dev.insight.ui

import com.intellij.ide.ActivityTracker
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.project.DumbAwareAction
import java.awt.Component

/** Panel-owned command state, shared by its toolbar and overflow presentations. */
internal class PanelCommand(
    text: String,
    description: String = text,
    private val perform: () -> Unit,
) : DumbAwareAction(text, description, null) {
    var text: String = text
        set(value) {
            if (field != value) {
                field = value
                ActivityTracker.getInstance().inc()
            }
        }
    var isEnabled: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                ActivityTracker.getInstance().inc()
            }
        }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    init {
        templatePresentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.text = text
        e.presentation.isEnabled = isEnabled
    }

    override fun actionPerformed(e: AnActionEvent) {
        if (isEnabled) perform()
    }
}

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
