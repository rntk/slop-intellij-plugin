package dev.insight.review.wall

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.util.ui.JBUI
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent

/** What a wall does for its keys, besides moving its [WallCamera]. */
internal interface WallCommands {
    val mode: WallMode
    val activePath: String?

    fun hasSummary(path: String): Boolean

    fun canReview(path: String): Boolean

    /** Scrolls the focused card's body or the page by a line, a [page], or to the [edge]. */
    fun navigate(
        dx: Int,
        dy: Int,
        page: Boolean = false,
        edge: Boolean = false,
    )

    /** Shows the whole wall. */
    fun fit()

    fun switchMode(next: WallMode)

    fun stepHunk(forward: Boolean)

    fun toggleFoldAll()

    /** Goes to the next card or the previous one. */
    fun step(forward: Boolean)

    /** Leaves the focused card, or clears the active one. */
    fun escapeCards()

    fun openActive()

    fun toggleActiveSummary()

    fun toggleActiveCompact()

    fun toggleActiveViewed()
}

/** One keyboard command of the wall, bound to its [strokes] while the surface has focus. */
internal class WallKey(
    val name: String,
    val strokes: List<KeyStroke>,
    val enabled: () -> Boolean = { true },
    val run: () -> Unit,
)

/** Which keys run which of the wall's [commands], and when. */
internal class WallKeys(
    private val page: WallCameraPage,
    private val camera: WallCamera,
    private val commands: WallCommands,
) {
    private val step = JBUI.scale(48)

    val all: List<WallKey> = scrollKeys() + zoomKeys() + skimKeys() + cardKeys()

    private fun key(
        code: Int,
        modifiers: Int = 0,
    ) = KeyStroke.getKeyStroke(code, modifiers)

    private fun menu(
        code: Int,
        extra: Int = 0,
    ) = listOf(key(code, InputEvent.CTRL_DOWN_MASK or extra), key(code, InputEvent.META_DOWN_MASK or extra))

    private fun pageStep(vertical: Boolean): Int =
        page
            .viewport()
            ?.size
            ?.let { if (vertical) it.height else it.width }
            ?.minus(step)
            ?.coerceAtLeast(step) ?: step

    /** Further than the page reaches either way. */
    private fun far(): Int = page.viewport()?.content?.let { maxOf(it.width, it.height) } ?: 0

    private fun scrollKeys() =
        listOf(
            WallKey("up", listOf(key(KeyEvent.VK_UP))) { commands.navigate(0, -step) },
            WallKey("down", listOf(key(KeyEvent.VK_DOWN))) { commands.navigate(0, step) },
            WallKey("left", listOf(key(KeyEvent.VK_LEFT), key(KeyEvent.VK_LEFT, SHIFT), key(KeyEvent.VK_UP, SHIFT))) {
                commands.navigate(-step, 0)
            },
            WallKey("right", listOf(key(KeyEvent.VK_RIGHT), key(KeyEvent.VK_RIGHT, SHIFT), key(KeyEvent.VK_DOWN, SHIFT))) {
                commands.navigate(step, 0)
            },
            WallKey("page-up", listOf(key(KeyEvent.VK_PAGE_UP), key(KeyEvent.VK_SPACE, SHIFT))) {
                commands.navigate(0, -pageStep(vertical = true), page = true)
            },
            WallKey("page-down", listOf(key(KeyEvent.VK_PAGE_DOWN), key(KeyEvent.VK_SPACE))) {
                commands.navigate(0, pageStep(vertical = true), page = true)
            },
            WallKey("page-left", listOf(key(KeyEvent.VK_PAGE_UP, SHIFT))) {
                commands.navigate(-pageStep(vertical = false), 0, page = true)
            },
            WallKey("page-right", listOf(key(KeyEvent.VK_PAGE_DOWN, SHIFT))) {
                commands.navigate(pageStep(vertical = false), 0, page = true)
            },
            WallKey("top", listOf(key(KeyEvent.VK_HOME))) { commands.navigate(0, -far(), edge = true) },
            WallKey("bottom", listOf(key(KeyEvent.VK_END))) { commands.navigate(0, far(), edge = true) },
            WallKey("start", menu(KeyEvent.VK_HOME)) { commands.navigate(-far(), -far(), edge = true) },
            WallKey("end", menu(KeyEvent.VK_END)) { commands.navigate(far(), far(), edge = true) },
        )

    private fun zoomKeys() =
        listOf(
            WallKey(
                "zoom-in",
                menu(KeyEvent.VK_EQUALS) + menu(KeyEvent.VK_EQUALS, SHIFT) + menu(KeyEvent.VK_PLUS) + menu(KeyEvent.VK_ADD),
            ) { camera.zoomBy(KEY_ZOOM) },
            WallKey("zoom-out", menu(KeyEvent.VK_MINUS) + menu(KeyEvent.VK_SUBTRACT)) { camera.zoomBy(1 / KEY_ZOOM) },
            WallKey("zoom-reset", menu(KeyEvent.VK_0) + menu(KeyEvent.VK_NUMPAD0)) { camera.zoomTo(1.0) },
            WallKey("zoom-fit", listOf(key(KeyEvent.VK_F)) + menu(KeyEvent.VK_0, SHIFT), { commands.mode == WallMode.CARDS }) {
                commands.fit()
            },
            WallKey("mode", listOf(key(KeyEvent.VK_M))) {
                commands.switchMode(if (commands.mode == WallMode.SKIM) WallMode.CARDS else WallMode.SKIM)
            },
        )

    private fun skimKeys(): List<WallKey> {
        val skim = { commands.mode == WallMode.SKIM }
        return listOf(
            WallKey("next-hunk", listOf(key(KeyEvent.VK_N)), skim) { commands.stepHunk(forward = true) },
            WallKey("previous-hunk", listOf(key(KeyEvent.VK_N, SHIFT)), skim) { commands.stepHunk(forward = false) },
            WallKey("fold-all", listOf(key(KeyEvent.VK_C, SHIFT)), skim) { commands.toggleFoldAll() },
        )
    }

    private fun cardKeys(): List<WallKey> {
        val hasActive = { commands.activePath != null }
        return listOf(
            WallKey("summary", listOf(key(KeyEvent.VK_S)), { commands.activePath?.let(commands::hasSummary) == true }) {
                commands.toggleActiveSummary()
            },
            WallKey("next-block", listOf(key(KeyEvent.VK_TAB))) { commands.step(forward = true) },
            WallKey("previous-block", listOf(key(KeyEvent.VK_TAB, SHIFT))) { commands.step(forward = false) },
            WallKey(
                "overview",
                listOf(key(KeyEvent.VK_ESCAPE)),
                { commands.mode == WallMode.CARDS && (camera.focusing || commands.activePath != null) },
            ) { commands.escapeCards() },
            WallKey("open", listOf(key(KeyEvent.VK_ENTER)), hasActive) { commands.openActive() },
            WallKey("compact", listOf(key(KeyEvent.VK_C)), hasActive) { commands.toggleActiveCompact() },
            WallKey("viewed", listOf(key(KeyEvent.VK_V)), { commands.activePath?.let(commands::canReview) == true }) {
                commands.toggleActiveViewed()
            },
        )
    }

    /** Binds every key on [surface], where its children keep the keys typed in them. */
    fun install(surface: JComponent) =
        all.forEach { key ->
            val action =
                object : AbstractAction(key.name) {
                    override fun actionPerformed(e: ActionEvent?) {
                        if (key.enabled()) key.run()
                    }

                    override fun isEnabled() = key.enabled()
                }
            surface.actionMap.put(key.name, action)
            key.strokes.forEach { surface.getInputMap(JComponent.WHEN_FOCUSED).put(it, key.name) }
            // Component shortcuts come before the IDE keymap, whose editor actions would otherwise take keys like Tab or Escape.
            // They reach the surface's children too, so typing in a chat window must not scroll or step the wall.
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) {
                    if (!typingOnWall(surface)) key.run()
                }

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = !typingOnWall(surface) && key.enabled()
                }

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }.registerCustomShortcutSet(CustomShortcutSet(*key.strokes.map { KeyboardShortcut(it, null) }.toTypedArray()), surface)
        }

    private companion object {
        const val SHIFT = InputEvent.SHIFT_DOWN_MASK
        const val KEY_ZOOM = 1.25
    }
}

/** Whether the keyboard is in an editable field, a chat/link-sites panel, or a child button/link of [surface], rather than the wall itself. */
internal fun typingOnWall(surface: JComponent): Boolean {
    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return false
    if (!SwingUtilities.isDescendingFrom(owner, surface)) return false
    if (owner is AbstractButton) return true
    if (SwingUtilities.getAncestorOfClass(WallChatPanel::class.java, owner) != null) return true
    if (SwingUtilities.getAncestorOfClass(WallLinkSitesPanel::class.java, owner) != null) return true
    return owner is JTextComponent && owner.isEditable
}
