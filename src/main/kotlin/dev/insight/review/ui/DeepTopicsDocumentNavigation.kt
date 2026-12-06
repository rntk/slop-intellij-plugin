package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.DeepTopicSpan
import dev.insight.codereview.DeepTopicsKey
import dev.insight.codereview.DeepTopicsViewPoint
import dev.insight.codereview.DeepTopicsViewReturn
import dev.insight.codereview.DeepTopicsZoom
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JLayeredPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.MenuSelectionManager
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.text.JTextComponent
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A zoomable document the navigation can keep its place in across rebuilds at another zoom: rows and columns for the zoom
 * anchor, and the space a sticky file header takes above a focused block.
 */
internal abstract class ZoomableDocumentPanel : JPanel(null) {
    abstract fun zoomAnchor(
        x: Double,
        y: Double,
    ): DeepTopicsZoomAnchor?

    abstract fun resolveZoomAnchor(
        anchor: DeepTopicsZoomAnchor,
        fallbackX: Double,
    ): Point2D.Double?

    abstract fun focusTopInset(file: Int): Int

    /** Set by the navigation. The lookup receives the current panel so it can run again after a zoom rebuild. */
    var focusBlock: ((targetIn: (ZoomableDocumentPanel) -> DocumentFocusTarget?) -> Unit)? = null
}

internal data class DocumentFocusTarget(
    val file: Int,
    val bounds: Rectangle,
)

/**
 * Zoom, keyboard scrolling and a jump in/out memory for the Deep topics Document view. Clicking a topic card or a code block
 * zooms the view to a fixed reading scale at the start of that block; Back (or Esc/Backspace) swaps the saved view with the
 * current one, so the same control toggles between the overview and the focused block.
 *
 * Rebuilding the document at a new zoom is too slow for every frame, so zooming plays on bitmaps in a
 * [DocumentZoomOverlay]: Ctrl/⌘+wheel scales a snapshot around the pointer at once, and the document is rebuilt only when the
 * snapshot drifts far from it or the gesture pauses, then cross-fades in. The layout does not scale uniformly (line heights
 * and paddings round), so every rebuild is placed by the file line and column under the anchor, not by scaling the scroll offset.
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
    private var panel: ZoomableDocumentPanel? = null
    private var backButton: JButton? = null
    private var zoomLabel: JLabel? = null
    private var glide: Timer? = null

    /** Invalidates placements queued by an older rebuild. */
    private var version = 0

    /** True while this navigation rebuilds the card, so [attach] can tell its own rebuilds from outside refreshes. */
    private var rebuilding = false
    private var overlay: DocumentZoomOverlay? = null
    private var wheel: WheelZoom? = null
    private var motion: Motion? = null

    /** Allows instant moves in headless tests; null animates only while the view is showing. */
    internal var animated: Boolean? = null

    val hasReturnPoint: Boolean get() = viewReturn.hasReturnPoint
    private val shortcuts = mutableListOf<DumbAwareAction>()

    /** Keys a host view adds, such as jumping between hits; installed with the navigation keys. */
    private val extraKeys = mutableListOf<Triple<String, List<String>, () -> Unit>>()

    /** Binds [strokes] to [action] while the document has focus, like the navigation keys. */
    fun addKey(
        name: String,
        strokes: List<String>,
        action: () -> Unit,
    ) {
        val key = Triple(name, strokes, action)
        extraKeys += key
        installKeys(host, listOf(key))
        scroll?.let { installKeys(it, listOf(key)) }
    }

    init {
        host.isFocusable = true
        installKeys(host)
    }

    /** A reader's spot: [viewportPoint] shows [viewPoint] (view pixels at [zoom]), tied to its file line and column. */
    private class Anchor(
        val viewportPoint: Point,
        val viewPoint: Point2D.Double,
        val zoom: Double,
        val content: DeepTopicsZoomAnchor?,
    )

    /** Ctrl/⌘+wheel in progress: [view] is what the overlay shows, scaled from the snapshot [from] of the real layout. */
    private inner class WheelZoom(
        var from: DocumentZoomSnapshot,
    ) {
        var view = from.view

        /** The pointer in the scroll pane's viewport. */
        var point = Point()

        /** The bitmap before the latest rebuild, fading out over [from]. */
        var previous: DocumentZoomSnapshot? = null
        var fade = 0.0
        var fadeStarted = 0L
        var rebuilding = false
        var settled = false
        val settle =
            Timer(WHEEL_SETTLE_MS) {
                settled = true
                advanceWheel()
            }.apply { isRepeats = false }
        val fadeTimer =
            Timer(1000 / 60) { wheelFadeFrame((System.nanoTime() - fadeStarted) / 1e6 / WHEEL_FADE_MS) }
                .apply { isCoalesce = true }
    }

    /** A rebuild played as a transition from the bitmap [from] to the rebuilt layout's [to]. */
    private inner class Motion(
        val from: DocumentZoomSnapshot,
        val duration: Double,
    ) {
        var to: DocumentZoomSnapshot? = null

        /** Zooms end where the old bitmap, scaled around the anchor, lands; [to] is rebased to appear there. */
        var toView: DocumentZoomView? = null
        var started = System.nanoTime()
        val timer = Timer(1000 / 60) { motionFrame((System.nanoTime() - started) / 1e6 / duration) }.apply { isCoalesce = true }
    }

    /** `Back | − 100% + | 100%`, as on the other document views. */
    fun controls(): JComponent {
        val back =
            PillButton(
                "Back",
                "deep-topics-back",
                "Return to the view before the last topic jump; press again to jump back in (Esc / Backspace)",
                icon = AllIcons.Actions.Back,
            ) { back() }.apply { isEnabled = viewReturn.hasReturnPoint }
        val label =
            object : JLabel(percent(wheel?.view?.zoom ?: zoom), SwingConstants.CENTER) {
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
            listOf(
                PillButton("100%", "deep-topics-zoom-reset", "Reset zoom (Ctrl/⌘ + 0)") { zoomTo(1.0) }.apply {
                    isEnabled = zoom != 1.0
                },
            ),
        ).apply { (layout as FlowLayout).alignment = FlowLayout.RIGHT }
    }

    /** Takes over a freshly built Document view: topic clicks, Ctrl/⌘+wheel and navigation keys. */
    fun attach(scroll: JScrollPane) {
        // A refresh from outside (new answers, filters) replaces the layout the overlay was showing.
        if (!rebuilding) stopAll()
        this.scroll = scroll
        val panel = descendants(scroll.viewport).filterIsInstance<ZoomableDocumentPanel>().firstOrNull()
        this.panel = panel
        panel?.focusBlock = ::focus
        (panel as? DeepTopicsDocumentPanel)?.let {
            it.focusTopic = ::focusTopic
            it.focusCode = ::focusCode
        }
        installWheel(scroll)
        installKeys(scroll)
        if (panel != null) {
            panel.isFocusable = true
            // The host keeps focus when zoom replaces the document. Leave existing mouse targets in place.
            val focus =
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e)) host.requestFocusInWindow()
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
        stopAll()
        version++
        shortcuts.forEach { it.unregisterCustomShortcutSet(host) }
        shortcuts.clear()
        scroll = null
        panel = null
    }

    fun back() {
        finishWheel()
        val target = viewReturn.swap(current() ?: return) ?: return
        backButton?.isEnabled = viewReturn.hasReturnPoint
        if (abs(target.zoom - zoom) < ZOOM_EPSILON) {
            animateTo(target.x, target.y)
            return
        }
        transition(target.zoom, null, Point(target.x, target.y)) { place(target.x, target.y) }
    }

    /** Zooms to [DeepTopicsZoom.FOCUS] and scrolls to the beginning of [span]'s code and card, remembering the way back. */
    fun focusTopic(span: DeepTopicSpan) =
        focus { panel ->
            (panel as? DeepTopicsDocumentPanel)?.topicBounds(span.key)?.let { DocumentFocusTarget(span.file, it) }
        }

    /** Zooms to [DeepTopicsZoom.FOCUS] and scrolls to the beginning of [atom]'s code block in [file], remembering the way back. */
    fun focusCode(
        file: Int,
        atom: DeepTopicSource,
    ) = focus { panel ->
        (panel as? DeepTopicsDocumentPanel)?.codeBounds(file, atom.path)?.let { DocumentFocusTarget(file, it) }
    }

    private fun focus(targetIn: (ZoomableDocumentPanel) -> DocumentFocusTarget?) {
        finishWheel()
        val scroll = scroll ?: return
        val panel = panel ?: return
        targetIn(panel) ?: return
        viewReturn.capture(current() ?: return)
        backButton?.isEnabled = true
        val next = DeepTopicsZoom.FOCUS
        if (abs(next - zoom) < FOCUS_EPSILON) {
            focusTarget(targetIn)?.let { animateTo(it.x, it.y) }
            return
        }
        transition(next, null, scroll.viewport.viewPosition) { focusTarget(targetIn)?.let { place(it.x, it.y) } }
    }

    /**
     * Zooms keeping the content under [anchor] (a point in the viewport) where it is: by default the pointer when it is over
     * the document, else the viewport's center.
     */
    fun zoomTo(
        requested: Double,
        anchor: Point? = null,
    ) {
        finishWheel()
        val next = DeepTopicsZoom.clamp(requested)
        if (abs(next - zoom) < ZOOM_EPSILON) {
            zoomLabel?.text = percent(zoom)
            return
        }
        val viewport = scroll?.viewport ?: return
        val point = anchor ?: pointerIn(viewport) ?: Point(viewport.extentSize.width / 2, viewport.extentSize.height / 2)
        val spot = anchorAt(point, viewPoint(point))
        val layered = layeredPane()
        if (layered != null && isAnimated()) {
            transition(next, SwingUtilities.convertPoint(viewport, point, layered), estimate(spot, next), ZOOM_MOTION_MS) { place(spot) }
        } else {
            rebuildAt(next, estimate(spot, next)) { place(spot) }
        }
    }

    fun navigate(key: DeepTopicsKey) {
        finishWheel()
        val viewport = scroll?.viewport ?: return
        val view = viewport.view ?: return
        stopMotion()
        // Successive presses continue from where the running glide is heading.
        val from = target ?: viewport.viewPosition
        val (x, y) =
            DeepTopicsZoom.keyScroll(
                key,
                from.x,
                from.y,
                JBUI.scale(KEY_STEP),
                viewport.extentSize.width,
                viewport.extentSize.height,
                view.width,
                view.height,
            )
        animateTo(x, y)
    }

    private fun current(): DeepTopicsViewPoint? {
        val position = scroll?.viewport?.viewPosition ?: return null
        return DeepTopicsViewPoint(zoom, position.x, position.y)
    }

    private fun viewPoint(viewportPoint: Point): Point2D.Double {
        val position = scroll?.viewport?.viewPosition ?: Point()
        return Point2D.Double((position.x + viewportPoint.x).toDouble(), (position.y + viewportPoint.y).toDouble())
    }

    /** The content at [viewPoint] (view pixels at the current zoom), shown at [viewportPoint]. */
    private fun anchorAt(
        viewportPoint: Point,
        viewPoint: Point2D.Double,
    ): Anchor {
        val view = scroll?.viewport?.view
        val panel = panel
        val content =
            if (view != null && panel != null) {
                val origin = SwingUtilities.convertPoint(panel, 0, 0, view)
                panel.zoomAnchor(viewPoint.x - origin.x, viewPoint.y - origin.y)
            } else {
                null
            }
        return Anchor(Point(viewportPoint), viewPoint, zoom, content)
    }

    /** A uniform guess of [anchor]'s scroll offset at [next], restored by the rebuilt card before [place] corrects it. */
    private fun estimate(
        anchor: Anchor,
        next: Double,
    ): Point {
        val ratio = next / anchor.zoom
        return Point(
            (anchor.viewPoint.x * ratio - anchor.viewportPoint.x).roundToInt().coerceAtLeast(0),
            (anchor.viewPoint.y * ratio - anchor.viewportPoint.y).roundToInt().coerceAtLeast(0),
        )
    }

    /** Scrolls the rebuilt, laid-out document so [anchor]'s content is back under the same viewport point. */
    private fun place(anchor: Anchor) {
        val viewport = scroll?.viewport ?: return
        val view = viewport.view ?: return
        val ratio = zoom / anchor.zoom
        val panel = panel
        val resolved =
            if (panel != null && anchor.content != null) {
                val origin = SwingUtilities.convertPoint(panel, 0, 0, view)
                panel.resolveZoomAnchor(anchor.content, anchor.viewPoint.x * ratio - origin.x)?.let {
                    Point2D.Double(it.x + origin.x, it.y + origin.y)
                }
            } else {
                null
            }
        val x = resolved?.x ?: (anchor.viewPoint.x * ratio)
        val y = resolved?.y ?: (anchor.viewPoint.y * ratio)
        place((x - anchor.viewportPoint.x).roundToInt(), (y - anchor.viewportPoint.y).roundToInt())
    }

    /** The scroll offset that shows the beginning of the block in the current view. */
    private fun focusTarget(targetIn: (ZoomableDocumentPanel) -> DocumentFocusTarget?): Point? {
        val viewport = scroll?.viewport ?: return null
        val panel = panel ?: return null
        val view = viewport.view ?: return null
        val target = targetIn(panel) ?: return null
        val rect = SwingUtilities.convertRectangle(panel, target.bounds, view)
        val (x, y) =
            DeepTopicsZoom.focusScroll(
                rect.x,
                rect.y,
                rect.x + rect.width,
                viewport.extentSize.width,
                viewport.extentSize.height,
                view.width,
                view.height,
                topInset = panel.focusTopInset(target.file),
            )
        return Point(x, y)
    }

    /**
     * Rebuilds the card at [next], lays it out and runs [placement] now and once more after queued layout, since the card
     * restores its remembered scroll ([estimate]) on its first usable layout.
     */
    private fun rebuildAt(
        next: Double,
        estimate: Point,
        placement: () -> Unit,
    ) {
        stopGlide()
        zoom = next
        val queued = ++version
        rememberScroll(estimate)
        val restoreFocus = focusOwner().let { it !== host && SwingUtilities.isDescendingFrom(it, host) }
        rebuilding = true
        try {
            rebuild()
        } finally {
            rebuilding = false
        }
        if (restoreFocus) host.requestFocusInWindow()
        layoutHost()
        placement()
        SwingUtilities.invokeLater {
            if (queued != version) return@invokeLater
            layoutHost()
            placement()
        }
    }

    /** Lays out the rebuilt card now, at the size its container already gives it. */
    private fun layoutHost() {
        var root: Component = host
        while (true) {
            val parent = root.parent ?: break
            if (root is JComponent && root.isValidateRoot) break
            root = parent
        }
        root.validate()
    }

    /**
     * Rebuilds at [next] once and plays the move on bitmaps of the views before and after. With a [zoomAnchor] (in the
     * layered pane), the old bitmap scales around it and the new layout fades in where it actually lands.
     */
    private fun transition(
        next: Double,
        zoomAnchor: Point?,
        estimate: Point,
        duration: Double = NAVIGATION_MOTION_MS,
        placement: () -> Unit,
    ) {
        val from = if (isAnimated()) shownSnapshot() else null
        stopMotion()
        rebuildAt(next, estimate, placement)
        if (from == null) return
        val motion = Motion(from, duration)
        this.motion = motion
        // The previous view covers the rebuilt card until the destination can be captured, after the queued placement.
        showOverlay(from, null, from.view, 0.0)
        val queued = version
        SwingUtilities.invokeLater {
            if (this.motion !== motion || queued != version) return@invokeLater
            val to =
                liveSnapshot() ?: run {
                    stopMotion()
                    return@invokeLater
                }
            if (zoomAnchor == null) {
                motion.to = to
            } else {
                val target = documentZoomAround(from.view, zoomAnchor, next)
                motion.toView = target
                motion.to = documentZoomRebase(to, to.view, target)
            }
            motion.started = System.nanoTime()
            if (animated == null) motion.timer.start()
        }
    }

    internal fun motionFrame(progress: Double) {
        if (wheel != null) {
            wheelFadeFrame(progress)
            return
        }
        val motion = motion ?: return
        if (animated == null && !host.isShowing) {
            stopMotion()
            return
        }
        val to = motion.to ?: return
        if (progress >= 1.0) {
            stopMotion()
            return
        }
        val t = easeDocumentZoom(progress)
        showOverlay(motion.from, to, documentZoomViewAt(motion.from.view, motion.toView ?: to.view, t), t)
    }

    internal val motionRunning: Boolean get() = motion != null || wheel != null

    // Ctrl/⌘+wheel

    private fun wheelZoom(
        factor: Double,
        point: Point,
    ) {
        if (!isAnimated() || layeredPane() == null) {
            zoomTo(zoom * factor, point)
            return
        }
        val wheel =
            wheel ?: run {
                stopMotion()
                stopGlide()
                // Wheel frames scale a bitmap of the real layout, so the gesture starts from what is laid out now.
                val from =
                    liveSnapshot() ?: run {
                        zoomTo(zoom * factor, point)
                        return
                    }
                WheelZoom(from).also { wheel = it }
            }
        val next = DeepTopicsZoom.clamp(wheel.view.zoom * factor)
        wheel.point = Point(point)
        wheel.settled = false
        wheel.view = documentZoomAround(wheel.view, hostPoint(point) ?: return, next)
        showWheel(wheel)
        zoomLabel?.text = percent(next)
        wheel.settle.restart()
        advanceWheel()
    }

    private fun showWheel(wheel: WheelZoom) {
        val previous = wheel.previous
        if (previous == null) {
            showOverlay(wheel.from, null, wheel.view, 0.0)
        } else {
            showOverlay(previous, wheel.from, wheel.view, wheel.fade)
        }
    }

    private fun wheelDrift(wheel: WheelZoom) = abs(ln(wheel.view.zoom / zoom))

    /** Rebuilds when the bitmap has drifted too far from the real layout or the gesture has paused; ends once both agree. */
    private fun advanceWheel() {
        val wheel = wheel ?: return
        if (wheel.rebuilding || wheel.previous != null) return
        val drift = wheelDrift(wheel)
        when {
            drift > ln(WHEEL_REBUILD_RATIO) || (wheel.settled && drift > ZOOM_EPSILON) -> rebuildWheel(wheel)
            wheel.settled -> stopWheel()
        }
    }

    /** The live content under the pointer; wheel views are in the live layout's coordinates at 100%. */
    private fun wheelAnchor(wheel: WheelZoom): Anchor {
        val host = hostPoint(wheel.point) ?: return anchorAt(wheel.point, viewPoint(wheel.point))
        val view = wheel.view
        return anchorAt(
            wheel.point,
            Point2D.Double(
                (view.content.x + (host.x - view.screen.x) / view.zoom) * zoom,
                (view.content.y + (host.y - view.screen.y) / view.zoom) * zoom,
            ),
        )
    }

    private fun rebuildWheel(wheel: WheelZoom) {
        wheel.rebuilding = true
        val next = wheel.view.zoom
        val spot = wheelAnchor(wheel)
        rebuildAt(next, estimate(spot, next)) { place(spot) }
        val queued = version
        // Runs after the rebuild has been placed.
        SwingUtilities.invokeLater {
            if (this.wheel !== wheel) return@invokeLater
            if (queued != version) {
                stopWheel()
                return@invokeLater
            }
            val fresh =
                liveSnapshot() ?: run {
                    stopWheel()
                    return@invokeLater
                }
            val shown = wheel.view
            val pointer =
                hostPoint(wheel.point) ?: run {
                    stopWheel()
                    return@invokeLater
                }
            // Steps taken during the rebuild continue from the new layout; the old bitmap fades out where it is.
            val view = documentZoomAround(fresh.view, pointer, shown.zoom)
            wheel.previous = documentZoomRebase(wheel.from, shown, view)
            wheel.from = fresh
            wheel.view = view
            wheel.rebuilding = false
            wheel.fade = 0.0
            wheel.fadeStarted = System.nanoTime()
            showWheel(wheel)
            if (animated == null) wheel.fadeTimer.start()
        }
    }

    private fun wheelFadeFrame(progress: Double) {
        val wheel = wheel ?: return
        if (wheel.previous == null) return
        if (progress < 1.0) {
            wheel.fade = easeDocumentZoom(progress)
            showWheel(wheel)
            return
        }
        wheel.fadeTimer.stop()
        wheel.previous = null
        wheel.fade = 0.0
        showWheel(wheel)
        advanceWheel()
    }

    /** Settles the wheel gesture now, as if it had paused. */
    internal fun commitWheel() {
        val wheel = wheel ?: return
        wheel.settle.stop()
        wheel.settled = true
        advanceWheel()
    }

    /** Other moves start from the real layout, so a pending wheel zoom is applied at once. */
    private fun finishWheel() {
        val wheel = wheel ?: return
        val pending = !wheel.rebuilding && wheelDrift(wheel) > ZOOM_EPSILON
        val spot = if (pending) wheelAnchor(wheel) else null
        val next = wheel.view.zoom
        stopWheel()
        spot?.let { rebuildAt(next, estimate(it, next)) { place(it) } }
    }

    private fun stopWheel() {
        wheel?.let {
            it.settle.stop()
            it.fadeTimer.stop()
        }
        wheel = null
        zoomLabel?.text = percent(zoom)
        if (motion == null) detachOverlay()
    }

    private fun stopMotion() {
        motion?.timer?.stop()
        motion = null
        if (wheel == null) detachOverlay()
    }

    private fun stopAll() {
        wheel?.let {
            it.settle.stop()
            it.fadeTimer.stop()
        }
        wheel = null
        stopMotion()
        stopGlide()
    }

    // Bitmaps and overlay

    /** Overlays live above the card wherever it is hosted, including IDE editor tabs. */
    private fun layeredPane(): JLayeredPane? = SwingUtilities.getRootPane(host)?.layeredPane

    private fun isAnimated() = animated ?: host.isShowing

    private fun hostPoint(viewportPoint: Point): Point? {
        val viewport = scroll?.viewport ?: return null
        return SwingUtilities.convertPoint(viewport, viewportPoint, layeredPane() ?: return null)
    }

    private fun liveSnapshot(): DocumentZoomSnapshot? {
        val view = scroll?.viewport?.view as? JComponent ?: return null
        val layered = layeredPane() ?: return null
        return captureDocumentZoom(view, view.visibleRect, zoom, layered, background(view))
    }

    /** What readers currently see: the overlay frame while one is shown, otherwise the live document. */
    private fun shownSnapshot(): DocumentZoomSnapshot? =
        overlay?.takeIf { it.view != null && it.parent != null }?.snapshot(host) ?: liveSnapshot()

    private fun showOverlay(
        from: DocumentZoomSnapshot,
        to: DocumentZoomSnapshot?,
        view: DocumentZoomView,
        fade: Double,
    ) {
        val layered = layeredPane() ?: return
        val fill = (scroll?.viewport?.view)?.let(::background) ?: UIUtil.getPanelBackground()
        val overlay = overlay ?: DocumentZoomOverlay(fill).also { overlay = it }
        overlay.fill = fill
        overlay.attach(layered)
        overlay.show(from, to, view, fade)
    }

    private fun detachOverlay() {
        overlay?.detach()
        overlay = null
    }

    private fun background(view: Component): Color =
        generateSequence(view) { it.parent }.firstOrNull { it.isOpaque }?.background ?: UIUtil.getPanelBackground()

    // Scroll glides at the same zoom

    private var target: Point? = null

    private fun animateTo(
        x: Int,
        y: Int,
    ) {
        stopGlide()
        val viewport = scroll?.viewport ?: return
        val from = viewport.viewPosition
        if (!isAnimated() || from == Point(x, y)) {
            place(x, y)
            return
        }
        target = Point(x, y)
        val started = System.nanoTime()
        glide =
            Timer(1000 / 60) {
                val t = (System.nanoTime() - started) / 1e6 / GLIDE_MS
                val e = DeepTopicsZoom.ease(t)
                place(from.x + ((x - from.x) * e).roundToInt(), from.y + ((y - from.y) * e).roundToInt())
                if (t >= 1.0) stopGlide()
            }.apply {
                isCoalesce = true
                start()
            }
    }

    private fun stopGlide() {
        glide?.stop()
        glide = null
        target = null
    }

    /** Scrolls the current view, which may have been rebuilt since a glide started, to [x], [y] within its bounds. */
    private fun place(
        x: Int,
        y: Int,
    ) {
        val viewport = scroll?.viewport ?: return
        val view = viewport.view ?: return
        val width = maxOf(view.width, view.preferredSize.width)
        val height = maxOf(view.height, view.preferredSize.height)
        val point =
            Point(
                x.coerceIn(0, (width - viewport.extentSize.width).coerceAtLeast(0)),
                y.coerceIn(0, (height - viewport.extentSize.height).coerceAtLeast(0)),
            )
        viewport.viewPosition = point
    }

    // Input

    /** Ctrl/⌘+wheel zooms around the pointer; plain wheel scrolls as before. */
    private fun installWheel(scroll: JScrollPane) {
        val natives = scroll.mouseWheelListeners.toList()
        natives.forEach(scroll::removeMouseWheelListener)
        scroll.addMouseWheelListener { event ->
            if (event.isControlDown || event.isMetaDown) {
                val rotation = event.preciseWheelRotation.coerceIn(-MAX_WHEEL_ROTATION, MAX_WHEEL_ROTATION)
                wheelZoom(WHEEL_STEP.pow(-rotation), SwingUtilities.convertPoint(event.component, event.point, scroll.viewport))
                event.consume()
            } else {
                finishWheel()
                stopGlide()
                natives.forEach { it.mouseWheelMoved(event) }
            }
        }
    }

    private fun pointerIn(component: Component): Point? = runCatching { component.mousePosition }.getOrNull()

    private fun focusOwner(): Component = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: host

    private fun acceptsKeys(): Boolean {
        val scroll = scroll ?: return false
        if (!SwingUtilities.isDescendingFrom(scroll, host) || MenuSelectionManager.defaultManager().selectedPath.isNotEmpty()) return false
        val owner = focusOwner()
        return owner !is JTextComponent && (owner === host || SwingUtilities.isDescendingFrom(owner, host))
    }

    private fun installKeys(
        component: JComponent,
        only: List<Triple<String, List<String>, () -> Unit>>? = null,
    ) {
        fun bind(
            name: String,
            strokes: List<String>,
            enabled: () -> Boolean = { true },
            action: () -> Unit,
        ) {
            val keys = strokes.map { KeyStroke.getKeyStroke(it) }
            for (key in keys) {
                component.getInputMap(JComponent.WHEN_FOCUSED).put(key, name)
                component.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(key, name)
            }
            component.actionMap.put(
                name,
                object : AbstractAction() {
                    override fun isEnabled() = acceptsKeys() && enabled()

                    override fun actionPerformed(e: ActionEvent) = action()
                },
            )
            if (component === host) {
                // The IDE resolves local shortcuts before its global editor and tool window shortcuts.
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
        }
        for ((name, strokes, action) in only ?: extraKeys) bind(name, strokes, action = action)
        if (only != null) return
        val keys =
            mapOf(
                DeepTopicsKey.UP to "UP",
                DeepTopicsKey.DOWN to "DOWN",
                DeepTopicsKey.LEFT to "LEFT",
                DeepTopicsKey.RIGHT to "RIGHT",
                DeepTopicsKey.PAGE_UP to "PAGE_UP",
                DeepTopicsKey.PAGE_DOWN to "PAGE_DOWN",
                DeepTopicsKey.HOME to "HOME",
                DeepTopicsKey.END to "END",
            )
        for ((key, stroke) in keys) bind("deep-topics-${key.name.lowercase()}", listOf(stroke)) { navigate(key) }
        bind("deep-topics-back", listOf("ESCAPE", "BACK_SPACE"), enabled = { hasReturnPoint }) { back() }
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
        const val GLIDE_MS = 220.0
        const val NAVIGATION_MOTION_MS = 260.0
        const val ZOOM_MOTION_MS = 160.0
        const val WHEEL_SETTLE_MS = 140
        const val WHEEL_FADE_MS = 90.0

        /** The wheel bitmap may scale this far from the real layout before the document is rebuilt mid-gesture. */
        const val WHEEL_REBUILD_RATIO = 1.5
        const val WHEEL_STEP = 1.15
        const val MAX_WHEEL_ROTATION = 3.0
        const val KEY_STEP = 48
        const val ZOOM_EPSILON = 1e-6

        /** A jump that would change the zoom by less than this only glides. */
        const val FOCUS_EPSILON = 0.05
    }
}
