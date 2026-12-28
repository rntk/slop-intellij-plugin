package dev.insight.canvas

import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import dev.insight.InsightBundle
import dev.insight.ui.popupAction
import dev.insight.ui.showActionPopup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JComponent

/**
 * The menu that starts a new session of [file], switches to another one saved in [store], or deletes the one shown, which
 * is [model]'s. [onSwitch] shows the session it is given, and [onStatus] says what went wrong. EDT.
 */
internal class CanvasSessionMenu(
    private val project: Project,
    private val scope: CoroutineScope,
    private val file: CanvasSessionFile,
    private val model: CanvasSessionModel,
    private val store: CanvasSessionStore?,
    private val onSwitch: (CanvasSession) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val directory = file.source.isDirectory

    /** Lists the saved sessions, then opens the menu below [button]. */
    fun show(button: JComponent) {
        scope.launch(Dispatchers.EDT) {
            val entries = store?.let { withContext(Dispatchers.IO) { it.list(file.rootPath) } }.orEmpty()
            val group =
                DefaultActionGroup().apply {
                    add(
                        popupAction("New session for this ${if (directory) "directory" else "file"}") {
                            onSwitch(CanvasSession.new(file.rootPath, file.source.name, directory = directory))
                        },
                    )
                    val others = entries.filter { it.id != model.session.id }
                    if (others.isNotEmpty()) {
                        addSeparator()
                        others.forEach { entry -> add(popupAction(canvasSessionLabel(entry)) { switchTo(entry.id) }) }
                    }
                    addSeparator()
                    add(popupAction("Delete current session…", enabled = store != null) { deleteCurrent() })
                }
            showActionPopup(MENU_PLACE, group, button, 0, button.height)
        }
    }

    private fun switchTo(id: String) {
        val store = store ?: return
        scope.launch(Dispatchers.EDT) {
            val next = withContext(Dispatchers.IO) { store.load(id) }
            if (next == null) onStatus("Could not load that session. See the IDE log.") else onSwitch(next)
        }
    }

    private fun deleteCurrent() {
        if (store == null) return
        val session = model.session
        val opened = session.cards.count { it.kind != CardKind.ROOT }
        val cards =
            if (opened == 1) {
                InsightBundle.message("dialog.canvas.cards.one")
            } else {
                InsightBundle.message("dialog.canvas.cards.many", opened.toString())
            }
        val confirmed =
            MessageDialogBuilder
                .yesNo(
                    InsightBundle.message("dialog.canvas.delete.title"),
                    InsightBundle.message("dialog.canvas.delete.message", session.title, cards),
                ).ask(project)
        if (!confirmed) return
        scope.launch(Dispatchers.EDT) {
            deleteCanvasSession(project, session.id).failureMessage?.let(onStatus)
        }
    }

    private companion object {
        const val MENU_PLACE = "InsightCanvasSessions"
    }
}
