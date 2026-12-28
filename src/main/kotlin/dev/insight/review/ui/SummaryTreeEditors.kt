package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.model.PatchSource
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.splitLineCount
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import kotlin.math.roundToInt

/** Native viewers kept live at once; "Unfold all source/diff" on a large subtree shows placeholders beyond this. */
private const val MAX_LIVE_EDITORS = 10
private const val DIFF_WIDTH = 960
private const val SOURCE_WIDTH = 800
private const val LINE_HEIGHT = 20

/** Title bar, resize handle and editor margins. */
private const val EDITOR_CHROME = 72
private const val MIN_EDITOR_HEIGHT = 300
private const val MAX_EDITOR_HEIGHT = 640

/**
 * The viewers of the opened file leaves on [canvas]. It owns the live ones, creating and disposing them; the files beyond the
 * budget show placeholders. [open] makes a file's frame, and [replaced] hears when one component takes another's place.
 */
internal class SummaryTreeEditors(
    private val canvas: JComponent,
    private val open: (SummaryLinkNode, ReviewSource) -> SummaryTreeEditorFrame,
    private val replaced: (old: JComponent, new: JComponent) -> Unit,
) {
    private class Slot(
        val node: SummaryLinkNode,
        val file: ReviewSource,
        val bounds: Rectangle,
    )

    /** Live native viewers, at most [MAX_LIVE_EDITORS]; the other opened files show a [placeholders] entry of the same bounds. */
    private val live = mutableMapOf<String, SummaryTreeEditorFrame>()

    /** Every opened file leaf of the current layout, in tree order, with the bounds its viewer takes. */
    private val slots = LinkedHashMap<String, Slot>()
    private val placeholders = mutableMapOf<String, JComponent>()

    val frames: Collection<SummaryTreeEditorFrame> get() = live.values

    /** The live viewers and the placeholders, some of which may be off the canvas. */
    val components: List<JComponent> get() = live.values + placeholders.values

    /** The file leaves opened in the current layout. */
    val openedKeys: Set<String> get() = slots.keys

    fun frame(key: String): SummaryTreeEditorFrame? = live[key]

    fun boundsOf(key: String): Rectangle? = slots[key]?.bounds

    /** Starts a layout: every opened file is [place]d again, then [endLayout] drops the ones that were not. */
    fun beginLayout() = slots.clear()

    /** Puts the viewer or placeholder of [node]'s [file] at [bounds], beneath the components placed before it. */
    fun place(
        node: SummaryLinkNode,
        file: ReviewSource,
        bounds: Rectangle,
        zoom: Double,
    ) {
        slots[node.key] = Slot(node, file, Rectangle(bounds))
        // A live viewer keeps its place; [sync] decides later which files get one.
        val editor = live[node.key]?.also { it.viewer.zoomText(zoom) } ?: placeholder(node.key, file)
        if (editor.parent === canvas) canvas.setComponentZOrder(editor, canvas.componentCount - 1) else canvas.add(editor)
        editor.bounds = bounds
    }

    fun endLayout() {
        live.keys.filter { it !in slots }.forEach { key ->
            live.remove(key)?.let { frame ->
                canvas.remove(frame)
                Disposer.dispose(frame.viewer.component as Disposable)
            }
        }
        placeholders.keys.retainAll(slots.keys)
    }

    /** Moves a live viewer between layouts. */
    fun move(
        key: String,
        location: Point,
    ) {
        live[key]?.location = location
        slots[key]?.bounds?.location = location
    }

    /** Resizes a live viewer between layouts. */
    fun resize(
        key: String,
        size: Dimension,
    ) {
        val frame = live[key] ?: return
        frame.size = size
        slots[key]?.bounds?.size = frame.size
        frame.revalidate()
    }

    /**
     * Keeps viewers in use, then fills the remaining [MAX_LIVE_EDITORS] slots nearest the center of [view] (or in tree
     * order without one). The other files show placeholders of the same bounds.
     */
    fun sync(view: Rectangle?) {
        val wanted =
            if (slots.size <= MAX_LIVE_EDITORS) {
                slots.keys
            } else {
                val focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                val pinned = live.keys.filterTo(LinkedHashSet()) { key -> key in slots && live.getValue(key).inUse(focusOwner) }
                liveSummaryViewers(
                    slots.mapValues { it.value.bounds },
                    pinned,
                    view?.let { Point(it.centerX.roundToInt(), it.centerY.roundToInt()) },
                    MAX_LIVE_EDITORS,
                )
            }
        var changed = false
        for (key in live.keys.filter { it !in wanted }) {
            val slot = slots[key]
            val frame = live.remove(key) ?: continue
            if (slot != null && frame.parent === canvas) swap(frame, placeholder(key, slot.file), slot.bounds)
            Disposer.dispose(frame.viewer.component as Disposable)
            changed = true
        }
        for (key in wanted) {
            if (key in live) continue
            val slot = slots[key] ?: continue
            val frame = open(slot.node, slot.file)
            live[key] = frame
            val shown = placeholders.remove(key)
            if (shown != null && shown.parent === canvas) {
                swap(shown, frame, slot.bounds)
            } else {
                canvas.add(frame)
                frame.bounds = slot.bounds
            }
            changed = true
        }
        if (changed) {
            canvas.revalidate()
            canvas.repaint()
        }
    }

    fun dispose() {
        live.values.forEach { Disposer.dispose(it.viewer.component as Disposable) }
        live.clear()
        placeholders.clear()
        slots.clear()
    }

    /** Stands in for an opened file's viewer while it is beyond the editor budget; it opens when scrolled near. */
    private fun placeholder(
        key: String,
        file: ReviewSource,
    ): JComponent =
        placeholders.getOrPut(key) {
            JPanel(BorderLayout()).apply {
                name = "summary-diff-placeholder:$key"
                border = JBUI.Borders.customLine(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground())
                add(
                    JLabel("${file.path} — scroll here to open").apply {
                        font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
                        foreground = UIUtil.getContextHelpForeground()
                        border = JBUI.Borders.empty(2, 6)
                    },
                    BorderLayout.NORTH,
                )
            }
        }

    private fun swap(
        old: JComponent,
        new: JComponent,
        bounds: Rectangle,
    ) {
        val z = canvas.getComponentZOrder(old)
        canvas.remove(old)
        canvas.add(new, z)
        new.bounds = Rectangle(bounds)
        replaced(old, new)
    }
}

/** The [pinned] files, then the ones whose [bounds] are nearest [center], up to [limit]; in the order of [bounds] without a center. */
internal fun liveSummaryViewers(
    bounds: Map<String, Rectangle>,
    pinned: Set<String>,
    center: Point?,
    limit: Int,
): Set<String> =
    bounds.entries
        .filter { it.key !in pinned }
        .sortedBy { (_, rect) -> center?.let { distanceSq(rect, it) } ?: 0L }
        .take(limit - pinned.size)
        .mapTo(LinkedHashSet(pinned)) { it.key }

/** Squared distance from [point] to [rect], 0 inside it. */
private fun distanceSq(
    rect: Rectangle,
    point: Point,
): Long {
    val dx = maxOf(rect.x - point.x, 0, point.x - (rect.x + rect.width)).toLong()
    val dy = maxOf(rect.y - point.y, 0, point.y - (rect.y + rect.height)).toLong()
    return dx * dx + dy * dy
}

/** An editor's size in unzoomed pixels before the reader resizes it: wide enough for a side-by-side diff, tall enough for much of the file. */
internal fun defaultSummaryViewerSize(file: ReviewSource): Dimension {
    val lines =
        maxOf(
            splitLineCount(file.text.orEmpty()),
            splitLineCount((file as? PatchSource)?.patch.orEmpty()),
        )
    val width = if (file is ReviewFile) DIFF_WIDTH else SOURCE_WIDTH
    return Dimension(width, (lines * LINE_HEIGHT + EDITOR_CHROME).coerceIn(MIN_EDITOR_HEIGHT, MAX_EDITOR_HEIGHT))
}
