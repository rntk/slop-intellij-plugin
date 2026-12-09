package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import kotlin.math.roundToInt

/**
 * The chat buttons of one file's wall, in a strip along its right edge: one on each atom's heading row, for the whole atom,
 * and one on each summary sentence. A button shows while the pointer is over its row ([hover]), while the row is the shown
 * part ([active]), or always once it has a chat. Placed in screen pixels by its host, like [AtomWallMarks].
 */
internal class AtomWallChatButtons(
    private val body: AtomWallBody,
    private val port: AtomChatPort,
    /** The chat key of a row's hit. */
    private val key: (AtomWallBody.Hit) -> String,
    private val open: (AtomWallBody.Hit) -> Unit,
) : JPanel(null) {
    private class Row(
        val hit: AtomWallBody.Hit,
        val top: Int,
        val bottom: Int,
        val button: AtomChatButton,
    )

    private val rows = mutableListOf<Row>()
    private var zoom = 0.0
    private var topClip = 0
    var onHover: (AtomWallBody.Hit?) -> Unit = {}
    var onFocus: (Rectangle) -> Unit = {}

    init {
        name = "atoms-chat-strip:${body.path}"
        isOpaque = false
        isFocusable = false
        for (block in body.blocks) {
            val title = unitTitle(block.entry.unit)
            add(AtomWallBody.Hit(block.entry, null), block.top, block.textTop, "the ${atomNoun(block)} $title")
            for (item in block.items) {
                add(AtomWallBody.Hit(block.entry, item.segment), item.top, item.bottom, "this sentence of $title")
            }
        }
    }

    private fun atomNoun(block: AtomWallBody.Block) = dev.insight.review.atoms.atomKindLabel(block.entry.unit.kind).lowercase()

    private fun add(
        hit: AtomWallBody.Hit,
        top: Int,
        bottom: Int,
        what: String,
    ) {
        val rowKey = key(hit)
        val button =
            AtomChatButton({ port.marker(rowKey) }, what) { open(hit) }.apply {
                name = "atoms-chat:${body.path}#${hit.entry.unit.id}.${hit.segment ?: "unit"}"
                addMouseListener(
                    object : MouseAdapter() {
                        override fun mouseEntered(e: MouseEvent) = onHover(hit)

                        override fun mouseExited(e: MouseEvent) = onHover(null)
                    },
                )
                addFocusListener(
                    object : FocusAdapter() {
                        override fun focusGained(e: FocusEvent) {
                            if (e.cause != FocusEvent.Cause.MOUSE_EVENT) onFocus(Rectangle(0, top, body.width, bottom - top))
                            repaint()
                        }

                        override fun focusLost(e: FocusEvent) = repaint()
                    },
                )
            }
        rows += Row(hit, top, bottom, button)
        add(button)
    }

    /** The width of the strip at 100%, which the wall leaves free of text. */
    val stripWidth: Int get() = JBUI.scale(AtomChatButton.SIZE + 2)

    /** The row under body pixel [y], which reveals its button; null hides every button without a chat. */
    fun hover(y: Int?) {
        val hit = y?.let { at -> rows.lastOrNull { at >= it.top && at < it.bottom }?.hit }
        for (row in rows) row.button.revealed = hit != null && row.hit == hit || row.hit == active
    }

    /** The shown part's row, whose button stays revealed. */
    var active: AtomWallBody.Hit? = null
        set(value) {
            if (field == value) return
            field = value
            for (row in rows) row.button.revealed = row.hit == value
        }

    /** Buttons for tests. */
    internal fun buttons(): List<AtomChatButton> = rows.map { it.button }

    /**
     * Lays the strip over [bounds] (screen pixels) at [zoom]; rows above [topClip] are under the sticky file header. Buttons
     * smaller than legible at a far zoom are left out.
     */
    fun place(
        bounds: Rectangle,
        zoom: Double,
        topClip: Int,
    ) {
        this.topClip = topClip.coerceIn(0, bounds.height)
        setBounds(bounds)
        isVisible = zoom >= MIN_ZOOM
        if (this.zoom == zoom) return
        this.zoom = zoom
        val scale = zoom.coerceAtMost(MAX_SCALE)
        val size = (JBUI.scale(AtomChatButton.SIZE) * scale).roundToInt().coerceAtLeast(1)
        for (row in rows) {
            val top = (row.top * zoom).roundToInt()
            val rowHeight = ((row.bottom - row.top) * zoom).roundToInt()
            // Centred on the row's first line, as the viewed checkbox is.
            val lineHeight = minOf(rowHeight, (body.firstLineHeight(row.hit) * zoom).roundToInt().coerceAtLeast(size))
            row.button.scale = scale
            row.button.setBounds(bounds.width - size, top + (lineHeight - size) / 2, size, size)
        }
    }

    override fun contains(
        x: Int,
        y: Int,
    ): Boolean = y >= topClip && super.contains(x, y)

    override fun paintChildren(g: Graphics) {
        val clipped = g.create()
        try {
            clipped.clipRect(0, topClip, width, height - topClip)
            super.paintChildren(clipped)
        } finally {
            clipped.dispose()
        }
    }

    internal companion object {
        /** Below this zoom the rows are too small to point at, and the buttons are hidden. */
        const val MIN_ZOOM = 0.55

        /** Buttons grow with the document only this far, so they stay quiet beside large text. */
        const val MAX_SCALE = 1.25
    }
}
