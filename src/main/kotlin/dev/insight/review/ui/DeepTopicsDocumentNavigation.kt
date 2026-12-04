package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.codereview.DeepTopicSpan
import dev.insight.codereview.DeepTopicsKey
import dev.insight.codereview.DeepTopicsViewPoint
import dev.insight.codereview.DeepTopicsViewReturn
import dev.insight.codereview.DeepTopicsZoom
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Zoom, keyboard scrolling and a jump in/out memory for the Deep topics Document view. Clicking a topic card zooms the view
 * onto that topic; Back (or Esc/Backspace) swaps the saved view with the current one, so the same control toggles between
 * the overview and the topic. Moves glide with a short ease-out; zoom changes rebuild the document at the new zoom.
 *
 * [rebuild] renders the card again at [zoom]; [rememberScroll] gives it the position to restore after layout.
 */
internal class DeepTopicsDocumentNavigation(
    private val host: JComponent,
    private val rebuild: () -> Unit,
    private val rememberScroll: (Point) -> Unit,
) {
    var zoom = 1.0
        private set
    private val viewReturn = DeepTopicsViewReturn()
    private var scroll: JScrollPane? = null
    private var panel: DeepTopicsDocumentPanel? = null
    private var backButton: JButton? = null
    private var zoomLabel: JLabel? = null
    private var wheelZoom: Double? = null
    private var wheelPoint = Point()
    private val wheelTimer = Timer(WHEEL_SETTLE_MS) { settleWheel() }.apply { isRepeats = false }
    private var motion: Timer? = null
    /** Invalidates placements queued by an older rebuild. */
    private var version = 0
    /** Allows instant moves in headless tests; null animates only while the view is showing. */
    internal var animated: Boolean? = null

    val hasReturnPoint: Boolean get() = viewReturn.hasReturnPoint

    /** `Back | − 100% + | 100%`, as on the other document views. */
    fun controls(): JComponent {
        val back = PillButton("Back", "deep-topics-back",
            "Return to the view before the last topic jump; press again to jump back in (Esc / Backspace)",
            icon = AllIcons.Actions.Back) { back() }.apply { isEnabled = viewReturn.hasReturnPoint }
        val label = object : JLabel(percent(zoom), SwingConstants.CENTER) {
            override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(44), JBUI.scale(TREE_CONTROL_HEIGHT_DP))
            override fun getMinimumSize(): Dimension = preferredSize
        }.apply {
            name = "deep-topics-zoom-level"
            font = JBFont.small()
            foreground = UIUtil.getLabelForeground()
        }
        backButton = back
        zoomLabel = label
        return pillToolbarRow(
            listOf(back),
            listOf(
                ToolbarIconButton(AllIcons.General.ZoomOut, "deep-topics-zoom-out", "Zoom out (Ctrl/⌘ + wheel, Ctrl/⌘ + −)") {
                    zoomTo(zoom / DeepTopicsZoom.STEP)
                }.apply { isEnabled = zoom > DeepTopicsZoom.MIN },
                label,
                ToolbarIconButton(AllIcons.General.ZoomIn, "deep-topics-zoom-in", "Zoom in (Ctrl/⌘ + wheel, Ctrl/⌘ + =)") {
                    zoomTo(zoom * DeepTopicsZoom.STEP)
                }.apply { isEnabled = zoom < DeepTopicsZoom.MAX },
            ),
            listOf(PillButton("100%", "deep-topics-zoom-reset", "Reset zoom (Ctrl/⌘ + 0)") { zoomTo(1.0) }.apply {
                isEnabled = zoom != 1.0
            }),
        ).apply { (layout as FlowLayout).alignment = FlowLayout.RIGHT }
    }

    /** Takes over a freshly built Document view: topic clicks, Ctrl/⌘+wheel and navigation keys. */
    fun attach(scroll: JScrollPane) {
        this.scroll = scroll
        val panel = descendants(scroll.viewport).filterIsInstance<DeepTopicsDocumentPanel>().firstOrNull()
        this.panel = panel
        panel?.focusTopic = ::focusTopic
        installWheel(scroll)
        installKeys(scroll)
        if (panel != null) {
            panel.isFocusable = true
            // Keys need focus inside the view; only components that already take the mouse get a listener, so routing is unchanged.
            val focus = object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (!(e.component.isFocusable && e.component.hasFocus())) panel.requestFocusInWindow()
                }
            }
            (listOf<Component>(panel) + descendants(panel).filter { it.mouseListeners.isNotEmpty() }).forEach { it.addMouseListener(focus) }
        }
    }

    /** Forgets the way back, for when the shown symbols change. */
    fun reset() {
        viewReturn.clear()
        backButton?.isEnabled = false
    }

    fun dispose() {
        wheelTimer.stop()
        stopMotion()
        version++
    }

    fun back() {
        val target = viewReturn.swap(current() ?: return) ?: return
        backButton?.isEnabled = viewReturn.hasReturnPoint
        if (abs(target.zoom - zoom) < ZOOM_EPSILON) { animateTo(target.x, target.y); return }
        // Rebuild around the view's center, then glide to the saved position.
        val start = anchoredStart(target.zoom, null) ?: return
        rebuildAt(target.zoom, start.x, start.y) { animateTo(target.x, target.y) }
    }

    /** Zooms so [span]'s code and card fill most of the viewport and glides it into the middle, remembering the way back. */
    fun focusTopic(span: DeepTopicSpan) {
        val scroll = scroll ?: return
        val panel = panel ?: return
        val viewport = scroll.viewport
        val bounds = panel.topicBounds(span.key) ?: return
        viewReturn.capture(current() ?: return)
        backButton?.isEnabled = true
        val next = DeepTopicsZoom.focusZoom(bounds.height, zoom, viewport.extentSize.height)
        if (abs(next - zoom) < FOCUS_EPSILON) { focusTarget(span.key)?.let { animateTo(it.x, it.y) }; return }
        val rect = SwingUtilities.convertRectangle(panel, bounds, viewport.view)
        val position = viewport.viewPosition
        // Anchor on the topic, so the rebuilt view starts near it and the glide is short.
        val start = anchoredStart(next, Point(rect.centerX.roundToInt() - position.x, rect.centerY.roundToInt() - position.y)) ?: return
        rebuildAt(next, start.x, start.y) { focusTarget(span.key)?.let { animateTo(it.x, it.y) } }
    }

    fun zoomTo(requested: Double, anchor: Point? = null) {
        val next = DeepTopicsZoom.clamp(requested)
        if (abs(next - zoom) < ZOOM_EPSILON) { zoomLabel?.text = percent(zoom); return }
        val start = anchoredStart(next, anchor) ?: return
        rebuildAt(next, start.x, start.y)
    }

    fun navigate(key: DeepTopicsKey) {
        val viewport = scroll?.viewport ?: return
        val view = viewport.view ?: return
        // Successive presses continue from where the running glide is heading.
        val from = target ?: viewport.viewPosition
        val (x, y) = DeepTopicsZoom.keyScroll(key, from.x, from.y, JBUI.scale(KEY_STEP),
            viewport.extentSize.width, viewport.extentSize.height, view.width, view.height)
        animateTo(x, y)
    }

    private fun current(): DeepTopicsViewPoint? {
        val position = scroll?.viewport?.viewPosition ?: return null
        return DeepTopicsViewPoint(zoom, position.x, position.y)
    }

    /** Where the view starts at [next] zoom so the content under [anchor] (the viewport's center by default) stays put. */
    private fun anchoredStart(next: Double, anchor: Point?): Point? {
        val viewport = scroll?.viewport ?: return null
        val point = anchor ?: Point(viewport.extentSize.width / 2, viewport.extentSize.height / 2)
        val position = viewport.viewPosition
        val (x, y) = DeepTopicsZoom.anchoredScroll(position.x, position.y, point.x, point.y, zoom, next)
        return Point(x, y)
    }

    /** The scroll offset that centers the topic with [key] in the current view. */
    private fun focusTarget(key: String): Point? {
        val viewport = scroll?.viewport ?: return null
        val panel = panel ?: return null
        val view = viewport.view ?: return null
        val rect = SwingUtilities.convertRectangle(panel, panel.topicBounds(key) ?: return null, view)
        val (x, y) = DeepTopicsZoom.focusScroll(rect.x, rect.y, rect.x + rect.width, rect.y + rect.height,
            viewport.extentSize.width, viewport.extentSize.height, view.width, view.height)
        return Point(x, y)
    }

    private fun rebuildAt(next: Double, x: Int, y: Int, then: (() -> Unit)? = null) {
        stopMotion()
        wheelTimer.stop()
        wheelZoom = null
        zoom = next
        val queued = ++version
        rememberScroll(Point(x, y))
        rebuild()
        if (then == null) return
        // The new scroll pane restores the anchor on layout, before the topic or Back glide starts.
        SwingUtilities.invokeLater {
            if (queued != version) return@invokeLater
            host.validate()
            then()
        }
    }

    private var target: Point? = null

    private fun animateTo(x: Int, y: Int) {
        stopMotion()
        val viewport = scroll?.viewport ?: return
        val from = viewport.viewPosition
        if (!(animated ?: viewport.isShowing) || from == Point(x, y)) { place(x, y); return }
        target = Point(x, y)
        val started = System.nanoTime()
        motion = Timer(1000 / 60) {
            val t = (System.nanoTime() - started) / 1e6 / MOTION_MS
            val e = DeepTopicsZoom.ease(t)
            place(from.x + ((x - from.x) * e).roundToInt(), from.y + ((y - from.y) * e).roundToInt())
            if (t >= 1.0) stopMotion()
        }.apply { isCoalesce = true; start() }
    }

    private fun stopMotion() {
        motion?.stop()
        motion = null
        target = null
    }

    /** Scrolls the current view, which may have been rebuilt since a glide started, to [x], [y] within its bounds. */
    private fun place(x: Int, y: Int) {
        val viewport = scroll?.viewport ?: return
        val view = viewport.view ?: return
        val width = maxOf(view.width, view.preferredSize.width)
        val height = maxOf(view.height, view.preferredSize.height)
        val point = Point(
            x.coerceIn(0, (width - viewport.extentSize.width).coerceAtLeast(0)),
            y.coerceIn(0, (height - viewport.extentSize.height).coerceAtLeast(0)),
        )
        viewport.viewPosition = point
    }

    /** Ctrl/⌘+wheel zooms around the pointer, coalesced until the gesture pauses; plain wheel scrolls as before. */
    private fun installWheel(scroll: JScrollPane) {
        val natives = scroll.mouseWheelListeners.toList()
        natives.forEach(scroll::removeMouseWheelListener)
        scroll.addMouseWheelListener { event ->
            if (event.isControlDown || event.isMetaDown) {
                val rotation = event.preciseWheelRotation.coerceIn(-MAX_WHEEL_ROTATION, MAX_WHEEL_ROTATION)
                val next = DeepTopicsZoom.clamp((wheelZoom ?: zoom) * WHEEL_STEP.pow(-rotation))
                wheelZoom = next
                wheelPoint = SwingUtilities.convertPoint(event.component, event.point, scroll.viewport)
                zoomLabel?.text = percent(next)
                wheelTimer.restart()
                event.consume()
            } else {
                stopMotion()
                natives.forEach { it.mouseWheelMoved(event) }
            }
        }
    }

    private fun settleWheel() {
        val next = wheelZoom ?: return
        wheelZoom = null
        zoomTo(next, wheelPoint)
    }

    private fun installKeys(scroll: JScrollPane) {
        val inputs = scroll.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        fun bind(name: String, strokes: List<String>, action: () -> Unit) {
            strokes.forEach { inputs.put(KeyStroke.getKeyStroke(it), name) }
            scroll.actionMap.put(name, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = action()
            })
        }
        val keys = mapOf(
            DeepTopicsKey.UP to "UP", DeepTopicsKey.DOWN to "DOWN", DeepTopicsKey.LEFT to "LEFT", DeepTopicsKey.RIGHT to "RIGHT",
            DeepTopicsKey.PAGE_UP to "PAGE_UP", DeepTopicsKey.PAGE_DOWN to "PAGE_DOWN", DeepTopicsKey.HOME to "HOME", DeepTopicsKey.END to "END",
        )
        for ((key, stroke) in keys) bind("deep-topics-${key.name.lowercase()}", listOf(stroke)) { navigate(key) }
        bind("deep-topics-back", listOf("ESCAPE", "BACK_SPACE")) { back() }
        bind("deep-topics-zoom-in", listOf("ctrl EQUALS", "ctrl PLUS", "ctrl ADD", "meta EQUALS", "meta PLUS", "meta ADD")) {
            zoomTo(zoom * DeepTopicsZoom.STEP)
        }
        bind("deep-topics-zoom-out", listOf("ctrl MINUS", "ctrl SUBTRACT", "meta MINUS", "meta SUBTRACT")) {
            zoomTo(zoom / DeepTopicsZoom.STEP)
        }
        bind("deep-topics-zoom-reset", listOf("ctrl 0", "ctrl NUMPAD0", "meta 0", "meta NUMPAD0")) { zoomTo(1.0) }
    }

    private fun percent(value: Double) = "${(value * 100).roundToInt()}%"

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList()) }

    private companion object {
        const val MOTION_MS = 220.0
        const val WHEEL_SETTLE_MS = 120
        const val WHEEL_STEP = 1.15
        const val MAX_WHEEL_ROTATION = 3.0
        const val KEY_STEP = 48
        const val ZOOM_EPSILON = 1e-6
        /** A jump that would change the zoom by less than this only glides. */
        const val FOCUS_EPSILON = 0.05
    }
}
