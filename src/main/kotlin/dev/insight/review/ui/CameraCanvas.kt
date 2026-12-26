package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollBar
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.codereview.DeepTopicsKey
import dev.insight.codereview.DeepTopicsZoom
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.UiMotion
import dev.insight.ui.firstFocus
import dev.insight.ui.paintFocusRing
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.JTable
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.MenuSelectionManager
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.ToolTipManager
import javax.swing.text.JTextComponent
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Where a camera view is and how it got there, kept by the host so a canvas rebuilt for new content (filters, levels)
 * opens where the previous one was and Back still leads to the same places.
 */
internal class CameraMemory {
    var camera: DocumentCamera? = null
    val history = ArrayDeque<DocumentCamera>()

    fun clear() {
        camera = null
        history.clear()
    }
}

/**
 * A document laid out once at 100% and shown through a [DocumentCamera]. Zooming and scrolling only move the camera and
 * repaint, so every frame is sharp and the content under the pointer stays exactly where it is. Plain wheel scrolls,
 * Ctrl/⌘+wheel zooms around the pointer, dragging pans, and a click is handed to [click]. Moves the camera makes on its own
 * (focusing a block, Back, keys, zoom buttons) fly along [DocumentCameras.flight], and a focused block is outlined while the
 * camera flies to it and briefly after, so readers can follow where it went.
 *
 * Subclasses paint the document in document pixels ([paintDocument]) and anything that keeps a readable size at every zoom,
 * such as sticky headers, labels and side columns, in screen pixels ([paintScreen]). Side columns that keep their width
 * when zoomed out override [layoutX] and [documentX]; vertical positions always scale uniformly.
 */
internal abstract class CameraCanvas(
    private val memory: CameraMemory = CameraMemory(),
) : AccessibleCanvas() {
    var camera = memory.camera ?: DocumentCamera(DeepTopicsZoom.INITIAL, 0.0, 0.0)
        private set

    /** Allows instant moves in headless tests; null animates only while the canvas is showing. */
    internal var animated: Boolean? = null

    private var flight: DocumentCameras.Flight? = null
    private var flightStarted = 0L
    private var pulse: Rectangle2D? = null
    private var pulseFadeStarted: Long? = null
    private val timer = Timer(1000 / 60) { tick() }.apply { isCoalesce = true }
    private val history get() = memory.history
    private var pointer: Point? = null
    private var pressed: Point? = null
    private var dragging = false
    private var captured = false
    private val listeners = mutableListOf<() -> Unit>()

    /** Whether a ring is painted around the canvas while it has the keyboard focus. */
    protected open val showsFocusRing: Boolean get() = true

    /** The document's size in document pixels. */
    protected abstract val contentSize: Dimension

    /** How far down the camera can go at [zoom], in document pixels; more than [contentSize] leaves blank room below the document. */
    protected open fun scrollableHeight(zoom: Double): Double = contentSize.height.toDouble()

    /** Paints the document into [g], which maps document pixels to the screen; [visible] is the area on screen. */
    protected abstract fun paintDocument(
        g: Graphics2D,
        visible: Rectangle2D,
        zoom: Double,
    )

    /** Paints on top of the document in screen pixels. */
    protected open fun paintScreen(g: Graphics2D) {}

    /** The pointer moved to [screen] over [document], or left the canvas (both null). */
    protected open fun hover(
        document: Point2D.Double?,
        screen: Point?,
    ) {}

    /** A left click (not a drag) at [screen] over [document]. */
    protected open fun click(
        document: Point2D.Double,
        screen: Point,
    ) {}

    /** A left press at [screen]; return true to capture the gesture (for a scrollbar), so [drag] and [release] get it instead of a camera pan. */
    protected open fun press(screen: Point): Boolean = false

    protected open fun drag(screen: Point) {}

    protected open fun release() {}

    /** A shift-wheel scroll of [amount] screen pixels at [screen]; return true if content there took it instead of the camera. */
    protected open fun scrollAt(
        screen: Point,
        amount: Double,
    ): Boolean = false

    /** Handles a click on an interactive region before the canvas applies its usual click behavior. */
    protected open fun handleClick(event: MouseEvent): Boolean = false

    /** Screen pixels a sticky header covers at the top of the viewport at [zoom], kept clear when focusing. */
    protected open fun stickyInset(zoom: Double): Double = 0.0

    /** Screen x, before scrolling, of document x [x] at [zoom]; must increase with [x] and be inverted by [documentX]. */
    protected open fun layoutX(
        x: Double,
        zoom: Double,
    ): Double = x * zoom

    protected open fun documentX(
        layout: Double,
        zoom: Double,
    ): Double = layout / zoom

    /** [layoutX] of document x 0 for the part of the document [paintDocument] draws, which scales uniformly. */
    protected open fun documentOrigin(zoom: Double): Double = 0.0

    open val hasReturnPoint: Boolean get() = history.isNotEmpty()

    init {
        isOpaque = true
        isFocusable = true
        firstFocus { this }
        background = UIUtil.getPanelBackground()
        ToolTipManager.sharedInstance().registerComponent(this)
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = repaint()

                override fun focusLost(e: FocusEvent) = repaint()
            },
        )
        val mouse =
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    requestFocusInWindow()
                    if (press(e.point)) {
                        captured = true
                        pressed = null
                        return
                    }
                    pressed = e.point
                    dragging = false
                }

                override fun mouseDragged(e: MouseEvent) {
                    if (captured) {
                        drag(e.point)
                        return
                    }
                    val start = pressed ?: return
                    if (!dragging && hypot((e.x - start.x).toDouble(), (e.y - start.y).toDouble()) < JBUI.scale(DRAG_SLOP)) return
                    if (!dragging) {
                        dragging = true
                        stopFlight()
                        cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                    }
                    moveTo(panBy(camera, -(e.x - start.x).toDouble(), -(e.y - start.y).toDouble()))
                    pressed = e.point
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (captured && SwingUtilities.isLeftMouseButton(e)) {
                        captured = false
                        release()
                        return
                    }
                    if (!SwingUtilities.isLeftMouseButton(e) || pressed == null) return
                    val wasDragging = dragging
                    pressed = null
                    dragging = false
                    if (wasDragging) {
                        updateHover()
                    } else if (!e.isPopupTrigger && e.clickCount <= 1 && !handleClick(e) && e.modifiersEx and MODIFIERS == 0) {
                        click(toDocument(e.point), e.point)
                    }
                }

                override fun mouseMoved(e: MouseEvent) {
                    pointer = e.point
                    updateHover()
                }

                override fun mouseExited(e: MouseEvent) {
                    pointer = null
                    if (!dragging) hover(null, null)
                }

                override fun mouseWheelMoved(e: MouseWheelEvent) = wheel(e)
            }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
        addComponentListener(
            object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) {
                    if (flight == null) moveTo(camera) else notifyChanged()
                }
            },
        )
    }

    override fun removeNotify() {
        // A replaced canvas stops; the memory already holds where its flight was going.
        timer.stop()
        flight?.let { camera = it.to }
        flight = null
        super.removeNotify()
    }

    /** Called whenever the camera or the way back changes, e.g. to update scrollbars and zoom controls. */
    fun onCameraChange(listener: () -> Unit) {
        listeners += listener
    }

    /** The content changed size; keeps the camera where it is as far as the new size allows. */
    protected fun contentChanged() {
        if (flight == null) moveTo(camera) else notifyChanged()
        repaint()
    }

    /** Back to the top-left at the current zoom with no way back, for when a different document is shown. */
    fun reset() {
        stopFlight()
        history.clear()
        pulse = null
        moveTo(DocumentCamera(camera.zoom, 0.0, 0.0))
    }

    open fun dispose() {
        timer.stop()
    }

    // Mapping between document and screen

    fun screenX(
        x: Double,
        at: DocumentCamera = camera,
    ): Double = layoutX(x, at.zoom) - layoutX(at.x, at.zoom)

    fun screenY(
        y: Double,
        at: DocumentCamera = camera,
    ): Double = (y - at.y) * at.zoom

    fun toScreen(
        document: Rectangle2D,
        at: DocumentCamera = camera,
    ): Rectangle2D.Double {
        val left = screenX(document.x, at)
        return Rectangle2D.Double(left, screenY(document.y, at), screenX(document.maxX, at) - left, document.height * at.zoom)
    }

    fun toDocument(
        screen: Point2D,
        at: DocumentCamera = camera,
    ): Point2D.Double = Point2D.Double(documentX(layoutX(at.x, at.zoom) + screen.x, at.zoom), at.y + screen.y / at.zoom)

    private fun zoomAround(
        from: DocumentCamera,
        anchor: Point2D,
        next: Double,
    ): DocumentCamera {
        val under = toDocument(anchor, from)
        return DocumentCamera(next, documentX(layoutX(under.x, next) - anchor.x, next), under.y - anchor.y / next)
    }

    private fun panBy(
        from: DocumentCamera,
        dx: Double,
        dy: Double,
    ): DocumentCamera = from.copy(x = documentX(layoutX(from.x, from.zoom) + dx, from.zoom), y = from.y + dy / from.zoom)

    /** [camera] with its x in layout pixels divided by zoom, where the uniform camera math applies. */
    private fun uniform(at: DocumentCamera) = at.copy(x = layoutX(at.x, at.zoom) / at.zoom)

    private fun fromUniform(at: DocumentCamera) = at.copy(x = documentX(at.x * at.zoom, at.zoom))

    private fun frame(zoom: Double): CameraFrame =
        CameraFrame(width.toDouble(), height.toDouble(), layoutX(contentSize.width.toDouble(), zoom) / zoom, scrollableHeight(zoom))

    /** [at] with its zoom and position kept inside the document. */
    protected fun clamp(at: DocumentCamera): DocumentCamera {
        val zoomed = at.copy(zoom = DeepTopicsZoom.clamp(at.zoom))
        if (width <= 0 || height <= 0) return zoomed
        return fromUniform(DocumentCameras.clamp(uniform(zoomed), frame(zoomed.zoom)))
    }

    private fun reveal(
        at: DocumentCamera,
        target: Rectangle2D,
        topInset: Double,
        margin: Double,
    ): DocumentCamera {
        val z = at.zoom
        val left = layoutX(target.x, z) / z
        val box = Rectangle2D.Double(left, target.y, layoutX(target.maxX, z) / z - left, target.height)
        return fromUniform(DocumentCameras.reveal(uniform(at), box, frame(z), topInset, margin))
    }

    // Camera moves

    /** Moves to [next] (clamped) at once, as for scrolling, dragging and zooming with the wheel. */
    protected open fun moveTo(next: DocumentCamera) = placeCamera(clamp(next))

    /** Shows [next] without clamping it, such as a frame of a flight the subclass plays itself. */
    protected fun placeCamera(next: DocumentCamera) {
        if (next == camera) return
        camera = next
        memory.camera = next
        repaint()
        notifyChanged()
        if (!dragging) updateHover()
    }

    protected fun notifyChanged() = listeners.forEach { it() }

    /** Whether timed effects run now: while showing, unless a test chose otherwise. */
    private fun isLive() = animated ?: isShowing

    /** Whether moves and layout changes animate now: while live, unless the reader asked for reduced motion. */
    protected fun isAnimated() = isLive() && !UiMotion.isReducedMotionEnabled()

    /**
     * Moves the camera by [dy] document pixels at once, as when content above the view changed height, so what the reader
     * sees stays put. A flight under way keeps its destination.
     */
    protected fun shiftCamera(dy: Double) {
        if (dy == 0.0 || flight != null) return
        camera = camera.copy(y = camera.y + dy)
        memory.camera = camera
    }

    /** Flies to [target] (clamped), or jumps there when not animating. */
    protected open fun flyTo(target: DocumentCamera) {
        val to = clamp(target)
        stopFlight()
        if (!isAnimated() || to == camera || width <= 0 || height <= 0) {
            moveTo(to)
            pulseFadeStarted = System.nanoTime()
            // With reduced motion the timer still runs, to take the outline away.
            if (pulse != null && isLive()) timer.start()
            return
        }
        memory.camera = to
        flight = DocumentCameras.flight(camera, to, width.toDouble(), height.toDouble())
        flightStarted = System.nanoTime()
        pulseFadeStarted = null
        timer.start()
    }

    private fun stopFlight() {
        if (flight == null) return
        flight = null
        memory.camera = camera
        pulseFadeStarted = System.nanoTime()
    }

    private fun tick() {
        val flight = flight
        if (flight != null) {
            val progress = if (flight.durationMs <= 0) 1.0 else (System.nanoTime() - flightStarted) / 1e6 / flight.durationMs
            if (progress >= 1.0) {
                this.flight = null
                moveTo(flight.to)
                pulseFadeStarted = System.nanoTime()
            } else {
                // In-flight frames may leave the clamp, e.g. zooming out on a long jump; the destination is clamped.
                camera = flight.at(progress)
                repaint()
                notifyChanged()
            }
        }
        val fade = pulseFadeStarted
        if (pulse != null && fade != null && (System.nanoTime() - fade) / 1e6 >= PULSE_MS) {
            pulse = null
            repaint()
        } else if (pulse != null) {
            repaint()
        }
        if (this.flight == null && pulse == null) timer.stop()
    }

    /** Where [target] (document pixels) is shown when focused from [current], for tests and the subclass. */
    internal fun focusCamera(
        target: Rectangle2D,
        anchor: Point2D?,
        current: DocumentCamera = camera,
    ): DocumentCamera {
        val zoom = DeepTopicsZoom.clamp(maxOf(current.zoom, DeepTopicsZoom.FOCUS))
        val screen = toScreen(target, current)
        val w = width.toDouble()
        val h = height.toDouble()
        // Zoom around where readers are looking: the click, else the target itself when it is on screen.
        val around =
            anchor ?: if (screen.intersects(0.0, 0.0, w, h)) {
                Point2D.Double(screen.x.coerceIn(0.0, w), screen.y.coerceIn(0.0, h))
            } else {
                null
            }
        val margin = JBUI.scale(FOCUS_MARGIN).toDouble()
        val zoomed =
            around?.let { zoomAround(current, it, zoom) }
                ?: DocumentCamera(zoom, documentX(layoutX(target.x, zoom) - margin, zoom), target.y - h * FAR_TARGET_TOP / zoom)
        return clamp(reveal(zoomed, target, stickyInset(zoom), margin))
    }

    /**
     * Brings [target] (document pixels) into view at a readable zoom with as little movement as possible, keeping what is
     * under [anchor] (screen pixels; the click) in place where it can, and outlines it. Back returns to where it came from.
     */
    protected fun focusOn(
        target: Rectangle2D,
        anchor: Point2D?,
    ) {
        val next = focusCamera(target, anchor)
        if (next != camera) remember()
        pulse = Rectangle2D.Double(target.x, target.y, target.width, target.height)
        flyTo(next)
        repaint()
    }

    /** Outlines [target] (document pixels) briefly, for subclasses that move the camera themselves. */
    protected fun outline(target: Rectangle2D) {
        pulse = Rectangle2D.Double(target.x, target.y, target.width, target.height)
        pulseFadeStarted = System.nanoTime()
        if (isLive()) timer.start()
        repaint()
    }

    private fun remember() {
        if (history.lastOrNull() != camera) history.addLast(camera)
        while (history.size > MAX_HISTORY) history.removeFirst()
        notifyChanged()
    }

    open fun back() {
        val target = history.removeLastOrNull() ?: return
        notifyChanged()
        pulse = null
        flyTo(target)
    }

    /** Zooms to [next], keeping the content under [anchor] (screen pixels; default the viewport center) in place. */
    fun zoomTo(
        next: Double,
        anchor: Point? = null,
    ) {
        val point = anchor ?: Point(width / 2, height / 2)
        flyTo(zoomAround(targetCamera, point, DeepTopicsZoom.clamp(next)))
    }

    /** What the camera shows or is flying to. */
    open val targetCamera: DocumentCamera get() = flight?.to ?: camera

    /** The zoom the camera shows or is flying to. */
    val targetZoom: Double get() = targetCamera.zoom

    open fun navigate(key: DeepTopicsKey) {
        val from = targetCamera
        val step = JBUI.scale(KEY_STEP).toDouble()
        val page = height * 0.9
        val next =
            when (key) {
                DeepTopicsKey.UP -> panBy(from, 0.0, -step)
                DeepTopicsKey.DOWN -> panBy(from, 0.0, step)
                DeepTopicsKey.LEFT -> panBy(from, -step, 0.0)
                DeepTopicsKey.RIGHT -> panBy(from, step, 0.0)
                DeepTopicsKey.PAGE_UP -> panBy(from, 0.0, -page)
                DeepTopicsKey.PAGE_DOWN -> panBy(from, 0.0, page)
                DeepTopicsKey.HOME -> from.copy(x = documentX(0.0, from.zoom), y = 0.0)
                DeepTopicsKey.END -> from.copy(y = contentSize.height.toDouble())
            }
        flyTo(next)
    }

    private fun wheel(e: MouseWheelEvent) {
        stopFlight()
        if (e.isControlDown || e.isMetaDown) {
            val rotation = e.preciseWheelRotation.coerceIn(-MAX_WHEEL_ROTATION, MAX_WHEEL_ROTATION)
            moveTo(zoomAround(camera, e.point, DeepTopicsZoom.clamp(camera.zoom * WHEEL_STEP.pow(-rotation))))
        } else {
            val amount = e.preciseWheelRotation * maxOf(e.scrollAmount, 1) * JBUI.scale(WHEEL_UNIT)
            if (e.isShiftDown && scrollAt(e.point, amount)) {
                e.consume()
                return
            }
            moveTo(if (e.isShiftDown) panBy(camera, amount, 0.0) else panBy(camera, 0.0, amount))
        }
        e.consume()
    }

    private fun updateHover() {
        val point = pointer ?: return
        hover(toDocument(point), point)
    }

    // Painting

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.color = background
            g2.fillRect(0, 0, width, height)
            val z = camera.zoom
            val document = g2.create() as Graphics2D
            try {
                document.translate(documentOrigin(z) - layoutX(camera.x, z), -camera.y * z)
                document.scale(z, z)
                val left = toDocument(Point2D.Double(0.0, 0.0))
                val right = toDocument(Point2D.Double(width.toDouble(), height.toDouble()))
                paintDocument(document, Rectangle2D.Double(left.x, left.y, right.x - left.x, right.y - left.y), z)
            } finally {
                document.dispose()
            }
            paintScreen(g2)
            paintPulse(g2)
            if (showsFocusRing && hasFocus()) paintFocusRing(g2, this, 4)
        } finally {
            g2.dispose()
        }
    }

    private fun paintPulse(g: Graphics2D) {
        val target = pulse ?: return
        val fade = pulseFadeStarted?.let { ((System.nanoTime() - it) / 1e6 / PULSE_MS).coerceIn(0.0, 1.0) } ?: 0.0
        val alpha = (255 * (1 - fade)).roundToInt()
        if (alpha <= 0) return
        val focus = JBUI.CurrentTheme.Focus.focusColor()
        val r = toScreen(target)
        val grow = JBUI.scale(2).toDouble()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color(focus.red, focus.green, focus.blue, alpha)
        g.stroke = BasicStroke(JBUI.scale(2).toFloat())
        val arc = JBUI.scale(6).toDouble()
        g.draw(RoundRectangle2D.Double(r.x - grow, r.y - grow, r.width + 2 * grow, r.height + 2 * grow, arc, arc))
    }

    // Scrollbars and controls

    /** The canvas with scrollbars that follow the camera. */
    fun withScrollbars(): JComponent = withScrollbars(verticalOnLeft = false)

    /** As above, with the vertical scrollbar on the left when [verticalOnLeft], as for the left one of two canvases. */
    fun withScrollbars(verticalOnLeft: Boolean): JComponent {
        val vertical = JBScrollBar(JBScrollBar.VERTICAL)
        val horizontal = JBScrollBar(JBScrollBar.HORIZONTAL)
        var syncing = false

        fun sync() {
            syncing = true
            try {
                val z = camera.zoom
                val bars =
                    listOf(
                        Bar(vertical, camera.y * z, scrollableHeight(z) * z, height.toDouble()),
                        Bar(horizontal, layoutX(camera.x, z), layoutX(contentSize.width.toDouble(), z), width.toDouble()),
                    )
                for ((bar, position, content, extent) in bars) {
                    val scrollable = content > extent + 0.5
                    bar.isEnabled = scrollable
                    if (scrollable) {
                        bar.setValues(position.roundToInt(), extent.roundToInt(), 0, content.roundToInt())
                    } else {
                        bar.setValues(0, 1, 0, 1)
                    }
                    bar.unitIncrement = JBUI.scale(WHEEL_UNIT)
                    bar.blockIncrement = (extent * 0.9).roundToInt().coerceAtLeast(1)
                }
            } finally {
                syncing = false
            }
        }
        vertical.addAdjustmentListener {
            if (!syncing && vertical.isEnabled) {
                stopFlight()
                moveTo(camera.copy(y = it.value / camera.zoom))
            }
        }
        horizontal.addAdjustmentListener {
            if (!syncing && horizontal.isEnabled) {
                stopFlight()
                moveTo(camera.copy(x = documentX(it.value.toDouble(), camera.zoom)))
            }
        }
        onCameraChange(::sync)
        // What fits changes with the size, even when the camera can stay where it is.
        addComponentListener(
            object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = sync()
            },
        )
        sync()
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            add(this@CameraCanvas, BorderLayout.CENTER)
            add(vertical, if (verticalOnLeft) BorderLayout.WEST else BorderLayout.EAST)
            add(horizontal, BorderLayout.SOUTH)
        }
    }

    private data class Bar(
        val bar: JBScrollBar,
        val position: Double,
        val content: Double,
        val extent: Double,
    )

    /** `Back | − 100% + | 100%`, kept in step with the camera. */
    fun controls(): JComponent {
        val back =
            PillButton(
                "Back",
                "document-back",
                "Return to where you were before the last jump (Esc / Backspace)",
                icon = AllIcons.Actions.Back,
            ) { back() }
        val label =
            object : JLabel("", SwingConstants.CENTER) {
                override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(44), JBUI.scale(TREE_CONTROL_HEIGHT_DP))

                override fun getMinimumSize(): Dimension = preferredSize
            }.apply {
                name = "document-zoom-level"
                font = JBFont.small()
                foreground = UIUtil.getLabelForeground()
            }
        val zoomOut =
            ToolbarIconButton(AllIcons.General.ZoomOut, "document-zoom-out", "Zoom out (Ctrl/⌘ + wheel, Ctrl/⌘ + −)") {
                zoomTo(targetZoom / DeepTopicsZoom.STEP)
            }
        val zoomIn =
            ToolbarIconButton(AllIcons.General.ZoomIn, "document-zoom-in", "Zoom in (Ctrl/⌘ + wheel, Ctrl/⌘ + =)") {
                zoomTo(targetZoom * DeepTopicsZoom.STEP)
            }
        val reset = PillButton("100%", "document-zoom-reset", "Reset zoom (Ctrl/⌘ + 0)") { zoomTo(1.0) }

        fun update() {
            val zoom = targetZoom
            label.text = "${(camera.zoom * 100).roundToInt()}%"
            back.isEnabled = hasReturnPoint
            zoomOut.isEnabled = zoom > DeepTopicsZoom.MIN + ZOOM_EPSILON
            zoomIn.isEnabled = zoom < DeepTopicsZoom.MAX - ZOOM_EPSILON
            reset.isEnabled = abs(zoom - 1.0) > ZOOM_EPSILON
        }
        onCameraChange(::update)
        update()
        return pillToolbarRow(listOf(back), listOf(zoomOut, label, zoomIn), listOf(reset)).apply {
            (layout as FlowLayout).alignment = FlowLayout.RIGHT
        }
    }

    /** A hairline in document pixels that stays one screen pixel wide at [zoom]. */
    protected fun hairline(zoom: Double) = BasicStroke((1 / zoom).toFloat())

    protected fun borderColor(): Color = JBColor.border()

    private companion object {
        const val DRAG_SLOP = 4
        const val WHEEL_STEP = 1.15
        const val MAX_WHEEL_ROTATION = 3.0
        const val WHEEL_UNIT = 16
        const val KEY_STEP = 48
        const val FOCUS_MARGIN = 8
        const val MAX_HISTORY = 50
        const val PULSE_MS = 900.0
        const val ZOOM_EPSILON = 1e-6

        /** A target that is off screen lands this far down the viewport (as a fraction of its height). */
        const val FAR_TARGET_TOP = 0.2
        val MODIFIERS = MouseEvent.SHIFT_DOWN_MASK or MouseEvent.CTRL_DOWN_MASK or MouseEvent.META_DOWN_MASK or MouseEvent.ALT_DOWN_MASK
    }
}

/**
 * Document columns left to right, each [Column.length] document pixels wide and drawn at [Column.scale] screen pixels per
 * document pixel at a zoom, so side columns can keep a readable width while the rest scales with the camera. Implements
 * [CameraCanvas.layoutX] and [CameraCanvas.documentX] for such documents.
 */
internal class CameraColumns(
    columns: List<Column>,
) {
    class Column(
        val length: Double,
        val scale: (Double) -> Double,
    )

    private val columns = columns.filter { it.length > 0 }

    fun layoutX(
        x: Double,
        zoom: Double,
    ): Double {
        var document = 0.0
        var layout = 0.0
        for ((index, column) in columns.withIndex()) {
            if (x <= document + column.length || index == columns.lastIndex || (x < 0 && index == 0)) {
                return layout + (x - document) * column.scale(zoom)
            }
            document += column.length
            layout += column.length * column.scale(zoom)
        }
        return x * zoom
    }

    fun documentX(
        layout: Double,
        zoom: Double,
    ): Double {
        var document = 0.0
        var at = 0.0
        for ((index, column) in columns.withIndex()) {
            val pixels = column.scale(zoom)
            if (layout <= at + column.length * pixels || index == columns.lastIndex || (layout < 0 && index == 0)) {
                return document + (layout - at) / pixels
            }
            document += column.length
            at += column.length * pixels
        }
        return layout / zoom
    }

    companion object {
        val UNIFORM: (Double) -> Double = { it }
    }
}

/**
 * [canvas] with its scrollbars, as tall as its content ([size], at 100%) up to [maxHeight]; with [keys], the navigation
 * and zoom keys work while focus is anywhere in it.
 */
internal fun cameraReadingArea(
    canvas: CameraCanvas,
    size: Dimension,
    maxHeight: Int,
    keys: Boolean = true,
): JComponent =
    canvas.withScrollbars().apply {
        preferredSize = Dimension(size.width, minOf(size.height, maxHeight))
        if (keys) CameraKeys(this).target = canvas
    }

/**
 * The navigation keys of a camera view, and [extra] keys such as jumping between hits, bound once on [host] for whichever
 * canvas is the current [target]. They work while focus is anywhere in [host] except a text field, and are also registered
 * as IDE shortcuts on [host], since the IDE resolves those before its own editor and tool window shortcuts.
 */
internal class CameraKeys(
    private val host: JComponent,
    extra: List<Triple<String, List<String>, () -> Unit>> = emptyList(),
) {
    var target: CameraCanvas? = null

    /** Allows keys while [host] is not showing, for headless tests. */
    internal var alwaysEnabled = false
    private val shortcuts = mutableListOf<DumbAwareAction>()

    init {
        host.isFocusable = true
        for (key in DeepTopicsKey.entries) bind("document-${key.name.lowercase()}", listOf(key.name)) { target?.navigate(key) }
        bind("document-back", listOf("ESCAPE", "BACK_SPACE"), enabled = { target?.hasReturnPoint == true }) { target?.back() }
        bind("document-zoom-in", listOf("ctrl EQUALS", "ctrl PLUS", "ctrl ADD", "meta EQUALS", "meta PLUS", "meta ADD")) {
            target?.let { it.zoomTo(it.targetZoom * DeepTopicsZoom.STEP) }
        }
        bind("document-zoom-out", listOf("ctrl MINUS", "ctrl SUBTRACT", "meta MINUS", "meta SUBTRACT")) {
            target?.let { it.zoomTo(it.targetZoom / DeepTopicsZoom.STEP) }
        }
        bind("document-zoom-reset", listOf("ctrl 0", "ctrl NUMPAD0", "meta 0", "meta NUMPAD0")) { target?.zoomTo(1.0) }
        for ((name, strokes, action) in extra) bind(name, strokes, action = action)
    }

    private fun acceptsKeys(): Boolean {
        val canvas = target ?: return false
        if (alwaysEnabled) return true
        if (!canvas.isShowing || !SwingUtilities.isDescendingFrom(canvas, host)) return false
        if (MenuSelectionManager.defaultManager().selectedPath.isNotEmpty()) return false
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return false
        if (owner is JTextComponent ||
            owner is JSlider ||
            owner is JComboBox<*> ||
            owner is JList<*> ||
            owner is JTree ||
            owner is JTable ||
            owner is AbstractButton
        ) {
            return false
        }
        return owner === canvas || owner === host || SwingUtilities.isDescendingFrom(owner, canvas)
    }

    private fun bind(
        name: String,
        strokes: List<String>,
        enabled: () -> Boolean = { true },
        action: () -> Unit,
    ) {
        val keys = strokes.map { KeyStroke.getKeyStroke(it) }
        for (key in keys) host.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(key, name)
        host.actionMap.put(
            name,
            object : AbstractAction() {
                override fun isEnabled() = acceptsKeys() && enabled()

                override fun actionPerformed(e: ActionEvent) = action()
            },
        )
        val shortcut =
            object : DumbAwareAction() {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = acceptsKeys() && enabled()
                }

                override fun actionPerformed(e: AnActionEvent) = action()
            }
        shortcut.registerCustomShortcutSet(CustomShortcutSet(*keys.map { KeyboardShortcut(it, null) }.toTypedArray()), host)
        shortcuts += shortcut
    }

    fun dispose() {
        shortcuts.forEach { it.unregisterCustomShortcutSet(host) }
        shortcuts.clear()
        target = null
    }
}

/**
 * What a host keeps for the camera documents it shows across rebuilds: where the camera was, and who takes over each new
 * document. A host that binds the navigation keys itself, once for its whole view, [ownsKeys].
 */
internal class DocumentCameraHost(
    val memory: CameraMemory,
    val ownsKeys: Boolean = false,
    val attach: (CameraCanvas) -> Unit = {},
)

/** Client property of a card that fills the page it is on, as a camera document does, instead of scrolling with it. */
internal const val FILLS_VIEWPORT = "insight.fillsViewport"
