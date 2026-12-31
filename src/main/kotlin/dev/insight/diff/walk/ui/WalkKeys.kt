package dev.insight.diff.walk.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.KeyStroke

/** What the walkthrough's canvas does for its keys. */
internal interface WalkCommands {
    /** Scrolls the focused card's code or the canvas by a step, a [page], or to the [edge]; [dx] and [dy] are directions. */
    fun navigate(
        dx: Int,
        dy: Int,
        page: Boolean = false,
        edge: Boolean = false,
    )

    /** Goes to the next card or the previous one. */
    fun step(forward: Boolean)

    /** Goes to the next unviewed change or the previous one. */
    fun stepUnviewed(forward: Boolean)

    /** Leaves the focused card, or clears the current one. */
    fun escape()

    fun resetZoom()

    fun zoomBy(factor: Double)

    fun fit()

    fun switchMode()

    fun openFocused()

    fun toggleFocusedSummary()

    fun toggleFocusedRows()

    fun toggleAllRows()

    fun toggleFocusedViewed(wholeFile: Boolean)

    fun toggleSteps()
}

/** One keyboard command of the canvas, bound to its [strokes] while the canvas has focus. */
private class WalkKey(
    val name: String,
    vararg strokes: String,
    val run: () -> Unit,
) {
    val strokes: List<KeyStroke> = strokes.map { requireNotNull(KeyStroke.getKeyStroke(it)) { "Invalid keystroke: $it" } }
}

/** Which keys run which of the canvas's [commands]. */
internal class WalkKeys(
    private val commands: WalkCommands,
) {
    private val all = scrollKeys() + cardKeys() + viewKeys()

    private fun scrollKeys() =
        listOf(
            WalkKey("walk-up", "UP", "KP_UP") { commands.navigate(0, -1) },
            WalkKey("walk-down", "DOWN", "KP_DOWN") { commands.navigate(0, 1) },
            WalkKey("walk-left", "LEFT", "KP_LEFT", "shift LEFT", "shift KP_LEFT", "shift UP", "shift KP_UP") { commands.navigate(-1, 0) },
            WalkKey("walk-right", "RIGHT", "KP_RIGHT", "shift RIGHT", "shift KP_RIGHT", "shift DOWN", "shift KP_DOWN") {
                commands.navigate(1, 0)
            },
            WalkKey("walk-page-up", "PAGE_UP", "shift SPACE") { commands.navigate(0, -1, page = true) },
            WalkKey("walk-page-down", "PAGE_DOWN", "SPACE") { commands.navigate(0, 1, page = true) },
            WalkKey("walk-page-left", "shift PAGE_UP") { commands.navigate(-1, 0, page = true) },
            WalkKey("walk-page-right", "shift PAGE_DOWN") { commands.navigate(1, 0, page = true) },
            WalkKey("walk-top", "HOME") { commands.navigate(0, -1, edge = true) },
            WalkKey("walk-bottom", "END") { commands.navigate(0, 1, edge = true) },
            WalkKey("walk-start", "ctrl HOME", "meta HOME") { commands.navigate(-1, -1, edge = true) },
            WalkKey("walk-end", "ctrl END", "meta END") { commands.navigate(1, 1, edge = true) },
        )

    private fun cardKeys() =
        listOf(
            WalkKey("walk-next", "TAB") { commands.step(forward = true) },
            WalkKey("walk-previous", "shift TAB") { commands.step(forward = false) },
            WalkKey("walk-next-unviewed", "typed n") { commands.stepUnviewed(forward = true) },
            WalkKey("walk-previous-unviewed", "typed N") { commands.stepUnviewed(forward = false) },
            WalkKey("walk-escape", "ESCAPE") { commands.escape() },
            WalkKey("walk-open-linked", "ENTER") { commands.openFocused() },
            WalkKey("walk-summary", "typed s", "typed S") { commands.toggleFocusedSummary() },
            WalkKey("walk-rows", "typed c") { commands.toggleFocusedRows() },
            WalkKey("walk-all-rows", "typed C") { commands.toggleAllRows() },
            WalkKey("walk-viewed", "typed v") { commands.toggleFocusedViewed(wholeFile = false) },
            WalkKey("walk-file-viewed", "typed V") { commands.toggleFocusedViewed(wholeFile = true) },
        )

    private fun viewKeys() =
        listOf(
            WalkKey("walk-zoom-reset", "typed 0", "ctrl 0", "ctrl NUMPAD0", "meta 0", "meta NUMPAD0") { commands.resetZoom() },
            WalkKey(
                "walk-zoom-in",
                "typed +",
                "typed =",
                "ctrl EQUALS",
                "ctrl PLUS",
                "ctrl ADD",
                "meta EQUALS",
                "meta PLUS",
                "meta ADD",
            ) { commands.zoomBy(WalkCanvas.KEY_ZOOM) },
            WalkKey("walk-zoom-out", "typed -", "ctrl MINUS", "ctrl SUBTRACT", "meta MINUS", "meta SUBTRACT") {
                commands.zoomBy(1 / WalkCanvas.KEY_ZOOM)
            },
            WalkKey("walk-fit", "typed f", "typed F") { commands.fit() },
            WalkKey("walk-mode", "typed m", "typed M") { commands.switchMode() },
            WalkKey("walk-steps", "typed l", "typed L") { commands.toggleSteps() },
        )

    fun install(canvas: JComponent) =
        all.forEach { key ->
            key.strokes.forEach { canvas.getInputMap(JComponent.WHEN_FOCUSED).put(it, key.name) }
            canvas.actionMap.put(
                key.name,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent?) = key.run()
                },
            )
            // The IDE keymap sees pressed keys before the input map does, and its editor actions take Tab, Escape, arrows and
            // pages; a component's own shortcuts come before those. Typed characters have no such rival.
            val pressed = key.strokes.filter { it.keyCode != KeyEvent.VK_UNDEFINED }
            if (pressed.isEmpty() || ApplicationManager.getApplication() == null) return@forEach
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = key.run()

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }.registerCustomShortcutSet(CustomShortcutSet(*pressed.map { KeyboardShortcut(it, null) }.toTypedArray()), canvas)
        }
}
