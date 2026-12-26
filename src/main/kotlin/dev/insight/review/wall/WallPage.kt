package dev.insight.review.wall

import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.SwingUtilities
import javax.swing.event.ChangeListener

/** The scroll pane a wall's [surface] is in, if any: follows the surface into a new one, listens to it and scrolls it. */
internal class WallPage(
    private val surface: JComponent,
    /** Whether scrolling must repaint the whole viewport, as the skim column's sticky headers would smear under its blitting. */
    private val repaintsWhole: () -> Boolean,
    onScrolled: () -> Unit,
    onResized: () -> Unit,
) : WallCameraPage {
    private var watched: JScrollPane? = null

    /** The scroll mode the page's viewport had before [repaintsWhole] took it over. */
    private var blitMode: Int? = null
    private val scrolled = ChangeListener { onScrolled() }
    private val resized =
        object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = onResized()
        }

    override val isShowing: Boolean get() = surface.isShowing

    private fun component(): JViewport? = SwingUtilities.getAncestorOfClass(JViewport::class.java, surface) as? JViewport

    fun scrollPane(): JScrollPane? = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, surface) as? JScrollPane

    override fun viewport(): WallViewport? {
        val viewport = component() ?: return null
        val view = viewport.view
        return WallViewport(
            viewport.viewPosition,
            viewport.size,
            view?.size ?: Dimension(),
            view?.let { SwingUtilities.convertPoint(surface, 0, 0, it) } ?: Point(0, 0),
        )
    }

    /** [point] of the surface in the viewport, or null outside one. */
    fun inViewport(point: Point): Point? = component()?.let { SwingUtilities.convertPoint(surface, point, it) }

    override fun moveTo(position: Point) {
        component()?.viewPosition = position
    }

    override fun relayout() {
        surface.revalidate()
        layoutNow()
    }

    override fun repaint() = surface.repaint()

    /** Lays the page out from its scroll pane down without waiting for the event queue. */
    fun layoutNow() {
        val root = scrollPane() ?: component()
        if (root == null) {
            surface.doLayout()
            return
        }
        if (root.isDisplayable) {
            root.validate()
            return
        }

        fun layoutDown(component: Container) {
            component.doLayout()
            component.components.filterIsInstance<Container>().forEach(::layoutDown)
        }
        layoutDown(root)
    }

    /** Lays out what was invalidated on the page, if the wall is in one. */
    fun validate() {
        (scrollPane() ?: component())?.validate()
    }

    /** Follows the surface into the scroll pane it is in now. */
    fun attach() = watch(scrollPane())

    fun detach() = watch(null)

    private fun watch(pane: JScrollPane?) {
        if (pane === watched) return
        watched?.removeComponentListener(resized)
        watched?.viewport?.removeChangeListener(scrolled)
        blitMode?.let { watched?.viewport?.scrollMode = it }
        blitMode = null
        watched = pane
        pane?.addComponentListener(resized)
        pane?.viewport?.addChangeListener(scrolled)
        applyScrollMode()
    }

    /** Applies a change of [repaintsWhole] to the page's viewport, or gives it back its own scroll mode. */
    fun applyScrollMode() {
        val viewport = watched?.viewport ?: return
        if (repaintsWhole()) {
            if (blitMode == null) blitMode = viewport.scrollMode
            viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
        } else {
            blitMode?.let {
                viewport.scrollMode = it
                blitMode = null
            }
        }
    }
}

/** Pans the page while a mouse button [accepts] is dragged on [target]; the pointer's screen travel is zoom-independent. */
internal class WallPan(
    private val page: WallPage,
    private val camera: WallCamera,
    private val target: JComponent,
    private val accepts: (MouseEvent) -> Boolean,
) : MouseAdapter() {
    private var pressed: Point? = null
    private var origin = Point()

    override fun mousePressed(e: MouseEvent) {
        if (!accepts(e)) return
        camera.stopAnimation()
        origin = page.viewport()?.position ?: return
        pressed = e.locationOnScreen
        target.cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
    }

    override fun mouseDragged(e: MouseEvent) {
        val start = pressed ?: return
        camera.scrollTo(origin.x - (e.locationOnScreen.x - start.x), origin.y - (e.locationOnScreen.y - start.y))
    }

    override fun mouseReleased(e: MouseEvent) {
        if (pressed == null) return
        pressed = null
        target.cursor = Cursor.getDefaultCursor()
    }
}
