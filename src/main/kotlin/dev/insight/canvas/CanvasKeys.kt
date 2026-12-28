package dev.insight.canvas

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.project.DumbAwareAction
import dev.insight.ui.zoomScaled
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent

/** What a canvas session does for its keys, besides zooming its [CanvasViewport]. */
internal interface CanvasCommands {
    /** Whether the canvas is shown and takes keys. */
    val active: Boolean

    /** Whether a card is focused or emphasised, or code is selected, for [escape] to leave. */
    val canEscape: Boolean

    /** Scrolls the focused card's code or the canvas by a step, a [page], or to the [edge]. */
    fun navigate(
        dx: Int,
        dy: Int,
        page: Boolean = false,
        edge: Boolean = false,
    )

    /** Returns to canvas navigation. */
    fun escape()

    /** Goes to the next card in opening order, or the previous one. */
    fun step(forward: Boolean)
}

/** One keyboard command of the canvas, bound to its [strokes] while the canvas has focus. */
internal class CanvasKey(
    val name: String,
    strokes: List<String>,
    val enabled: () -> Boolean = { true },
    val run: () -> Unit,
) {
    val strokes: List<KeyStroke> = strokes.map { requireNotNull(KeyStroke.getKeyStroke(it)) { "Invalid keystroke: $it" } }
}

/**
 * Which keys run which of the canvas's [commands], and when. Arrows, pages, Space and Home/End scroll a focused card's
 * code on its scrollable axes, and the canvas otherwise. Escape or empty space returns to canvas navigation; Tab moves
 * between cards in opening order.
 */
internal class CanvasKeys(
    private val surface: CanvasSurface,
    private val viewport: CanvasViewport,
    private val commands: CanvasCommands,
) {
    val all: List<CanvasKey> = scrollKeys() + escapeKey() + zoomKeys() + cardKeys()

    private fun step() = zoomScaled(KEY_SCROLL_STEP, surface.zoom)

    private fun page(vertical: Boolean) = maxOf(viewport.viewRect.let { if (vertical) it.height else it.width } - step(), step())

    private fun scrollKeys() =
        listOf(
            CanvasKey("up", listOf("UP", "KP_UP")) { commands.navigate(0, -step()) },
            CanvasKey("down", listOf("DOWN", "KP_DOWN")) { commands.navigate(0, step()) },
            CanvasKey("left", listOf("LEFT", "KP_LEFT", "shift LEFT", "shift KP_LEFT", "shift UP", "shift KP_UP")) {
                commands.navigate(-step(), 0)
            },
            CanvasKey("right", listOf("RIGHT", "KP_RIGHT", "shift RIGHT", "shift KP_RIGHT", "shift DOWN", "shift KP_DOWN")) {
                commands.navigate(step(), 0)
            },
            CanvasKey("page-up", listOf("PAGE_UP", "shift SPACE")) { commands.navigate(0, -page(true), page = true) },
            CanvasKey("page-down", listOf("PAGE_DOWN", "SPACE")) { commands.navigate(0, page(true), page = true) },
            CanvasKey("page-left", listOf("shift PAGE_UP")) { commands.navigate(-page(false), 0, page = true) },
            CanvasKey("page-right", listOf("shift PAGE_DOWN")) { commands.navigate(page(false), 0, page = true) },
            CanvasKey("top", listOf("HOME")) { commands.navigate(0, -FAR, edge = true) },
            CanvasKey("bottom", listOf("END")) { commands.navigate(0, FAR, edge = true) },
            CanvasKey("start", listOf("ctrl HOME", "meta HOME")) { commands.navigate(-FAR, -FAR, edge = true) },
            CanvasKey("end", listOf("ctrl END", "meta END")) { commands.navigate(FAR, FAR, edge = true) },
        )

    private fun escapeKey() =
        CanvasKey("escape", listOf("ESCAPE"), { commands.canEscape || focusedCanvasViewer() != null }) { commands.escape() }

    // Typed keys follow the keyboard layout, and the numeric keypad types the same characters.
    private fun zoomKeys() =
        listOf(
            CanvasKey(
                "zoom-in",
                listOf(
                    "typed +",
                    "typed =",
                    "ctrl EQUALS",
                    "meta EQUALS",
                    "ctrl shift EQUALS",
                    "meta shift EQUALS",
                    "ctrl PLUS",
                    "meta PLUS",
                    "ctrl ADD",
                    "meta ADD",
                ),
            ) { viewport.zoomStep(CANVAS_ZOOM_STEP) },
            CanvasKey("zoom-out", listOf("typed -", "ctrl MINUS", "meta MINUS", "ctrl SUBTRACT", "meta SUBTRACT")) {
                viewport.zoomStep(1 / CANVAS_ZOOM_STEP)
            },
            CanvasKey("zoom-reset", listOf("typed 0", "ctrl 0", "meta 0", "ctrl NUMPAD0", "meta NUMPAD0")) { viewport.glideZoom(1.0) },
        )

    private fun cardKeys() =
        listOf(
            CanvasKey("next-card", listOf("TAB")) { commands.step(forward = true) },
            CanvasKey("previous-card", listOf("shift TAB")) { commands.step(forward = false) },
        )

    /** Binds every key on the surface, where its children keep the keys typed in them. */
    fun install() = all.forEach(::bind)

    private fun bind(key: CanvasKey) {
        fun enabled() = commands.active && key.enabled()

        key.strokes.forEach { surface.getInputMap(JComponent.WHEN_FOCUSED).put(it, key.name) }
        val shortcuts = key.strokes.filter { it.keyCode != 0 }.map { KeyboardShortcut(it, null) }
        if (shortcuts.isNotEmpty()) {
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) {
                    if (commands.active && acceptsFocus() && key.enabled()) key.run()
                }

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = commands.active && acceptsFocus() && key.enabled()
                }

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }.registerCustomShortcutSet(CustomShortcutSet(*shortcuts.toTypedArray()), surface)
        }
        surface.actionMap.put(
            key.name,
            object : AbstractAction(key.name) {
                override fun actionPerformed(e: ActionEvent?) {
                    if (enabled()) key.run()
                }

                override fun isEnabled() = enabled()
            },
        )
    }

    private fun acceptsFocus(): Boolean {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        return owner != null && (owner === surface || SwingUtilities.isDescendingFrom(owner, surface)) && !typingOnCanvas(surface)
    }

    private companion object {
        const val KEY_SCROLL_STEP = 72

        /** Further than the canvas reaches either way. */
        const val FAR = Int.MAX_VALUE / 2
    }
}

/** Whether the keyboard is in an editable field on [surface], such as a chat input, which keeps its keys and focus. */
internal fun typingOnCanvas(surface: JComponent): Boolean {
    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
    return owner is JTextComponent && owner.isEditable && SwingUtilities.isDescendingFrom(owner, surface)
}

/** The source or diff viewer that has the keyboard, unless it is in an editable field there. */
internal fun focusedCanvasViewer(): Component? {
    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return null
    if (owner is JTextComponent && owner.isEditable) return null
    return generateSequence(owner) { it.parent }.firstOrNull { it is CanvasSourcePane || it is CanvasDiffPane }
}
