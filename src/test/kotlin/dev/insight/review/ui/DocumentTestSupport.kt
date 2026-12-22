package dev.insight.review.ui

import dev.insight.review.ReviewSource
import dev.insight.testing.descendants
import java.awt.Component
import java.awt.Container
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import java.awt.image.BufferedImage

/** Paints [canvas] once, as a frame on screen would, so links and headers of that frame can be hit. */
internal fun paintOnce(canvas: CameraCanvas) {
    val image = BufferedImage(canvas.width.coerceAtLeast(1), canvas.height.coerceAtLeast(1), BufferedImage.TYPE_INT_ARGB)
    val graphics = image.createGraphics()
    try {
        canvas.paint(graphics)
    } finally {
        graphics.dispose()
    }
}

internal fun movePointer(
    canvas: CameraCanvas,
    at: Point2D,
) = canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, at.x.toInt(), at.y.toInt(), 0, false))

internal fun leavePointer(canvas: CameraCanvas) = canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_EXITED, 0, 0, -5, -5, 0, false))

/** A left click (press and release in place) at [at]. */
internal fun clickAt(
    canvas: Component,
    at: Point2D,
) {
    val x = at.x.toInt()
    val y = at.y.toInt()
    canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_PRESSED, 0, MouseEvent.BUTTON1_DOWN_MASK, x, y, 1, false, MouseEvent.BUTTON1))
    canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_RELEASED, 0, 0, x, y, 1, false, MouseEvent.BUTTON1))
}

/** Paints [panel] and clicks the painted link labeled [label]; false when no such link is in view. */
internal fun clickLink(
    panel: DocumentColumnsPanel,
    label: String,
): Boolean {
    paintOnce(panel)
    val area = panel.linkAreas().firstOrNull { it.first == label }?.second ?: return false
    clickAt(panel, Point2D.Double(area.centerX, area.centerY))
    return true
}

/** The painted links' labels in the last frame. */
internal fun linkLabels(panel: DocumentColumnsPanel): List<String> {
    paintOnce(panel)
    return panel.linkAreas().map { it.first }
}

/** The entry menus of every rail card and file in the Document panels under [root], as right clicks would show them. */
internal fun documentEntryMenus(root: Container): List<javax.swing.JPopupMenu> =
    documentPanels(root).flatMap { panel ->
        (panel.railKeys + (0 until panel.sectionCount).mapNotNull(panel::sectionPath).map { "file:$it" }).mapNotNull(panel::entryMenu)
    }

/** The entry menu of rail card or `file:<path>` [key] in the Document panel under [root], if any. */
internal fun documentEntryMenu(
    root: Container,
    key: String,
): javax.swing.JPopupMenu? = documentPanels(root).firstNotNullOfOrNull { it.entryMenu(key) }

/** Shows file [path] of the Document under [root] and clicks the link [label] painted in its header; false if there is none. */
internal fun clickFileLink(
    root: Container,
    path: String,
    label: String,
): Boolean {
    val panel = documentPanelWith(root, "file:$path") ?: return false
    panel.animated = false
    val index = (0 until panel.sectionCount).first { panel.sectionPath(it) == path }
    panel.focusFile(index)
    paintOnce(panel)
    val section = panel.sectionBounds(index)!!
    val top = panel.screenOf(Point2D.Double(section.x.toDouble(), section.y.toDouble())).y
    val bottom = panel.screenOf(Point2D.Double(section.x.toDouble(), section.maxY)).y
    val area =
        panel.linkAreas().firstOrNull { (text, area) -> text == label && area.centerY >= maxOf(top, 0.0) && area.centerY <= bottom }?.second
            ?: return false
    clickAt(panel, Point2D.Double(area.centerX, area.centerY))
    return true
}

/** Clicks the link [label] painted on rail card [key] of the Document under [root]; false if there is none. */
internal fun clickCardLink(
    root: Container,
    key: String,
    label: String,
): Boolean {
    val panel = documentPanelWith(root, key) ?: return false
    paintOnce(panel)
    val card = panel.railCardOnScreen(key) ?: return false
    val area =
        panel.linkAreas().firstOrNull { (text, area) -> text == label && card.contains(area.centerX, area.centerY) }?.second ?: return false
    clickAt(panel, Point2D.Double(area.centerX, area.centerY))
    return true
}

/** Labels of the links painted in every Document panel under [root]. */
internal fun documentLinkLabels(root: Container): List<String> =
    documentPanels(root).onEach(::showAllColumns).flatMap { panel ->
        // Every file's header, in turn, so links of files out of view count too.
        (0 until panel.sectionCount)
            .flatMap { index ->
                panel.animated = false
                panel.focusFile(index)
                linkLabels(panel)
            }.ifEmpty { linkLabels(panel) }
    }

private fun documentPanelWith(
    root: Container,
    key: String,
): DocumentColumnsPanel? =
    documentPanels(root)
        .firstOrNull { panel ->
            key in panel.railKeys || (0 until panel.sectionCount).any { "file:${panel.sectionPath(it)}" == key }
        }?.also(::showAllColumns)

/** Widens [panel] so every column, the rail included, is in view at 100%. */
private fun showAllColumns(panel: DocumentColumnsPanel) {
    panel.animated = false
    panel.setSize(maxOf(panel.width, panel.preferredDocumentSize().width), maxOf(panel.height, 600))
}

/** The Document panels in [root], [root] itself included. */
private fun documentPanels(root: Container): List<DocumentColumnsPanel> =
    (listOf(root) + descendants(root)).filterIsInstance<DocumentColumnsPanel>()

/** [count] is the click count the events report, 2 for the second click of a double click. */
internal fun clickAt(
    canvas: Component,
    at: Point2D,
    count: Int,
) {
    val x = at.x.toInt()
    val y = at.y.toInt()
    canvas.dispatchEvent(
        MouseEvent(canvas, MouseEvent.MOUSE_PRESSED, 0, MouseEvent.BUTTON1_DOWN_MASK, x, y, count, false, MouseEvent.BUTTON1),
    )
    canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_RELEASED, 0, 0, x, y, count, false, MouseEvent.BUTTON1))
}

/** A Document panel with no behaviour of its own, laid out with [files] when there are any. */
internal class StubDocumentPanel(
    files: List<ReviewSource> = emptyList(),
    summaries: Map<String, String?> = emptyMap(),
) : DocumentColumnsPanel() {
    init {
        if (files.isNotEmpty()) layoutDocument(files, summaries, emptyList(), 0)
    }

    override fun openFile(file: ReviewSource) {}

    override fun isSelected(item: RailItem) = false

    override fun select(item: RailItem) {}
}
