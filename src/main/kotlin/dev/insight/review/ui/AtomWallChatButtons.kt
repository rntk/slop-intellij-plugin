package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.review.atoms.AtomRef
import dev.insight.review.atoms.atomKindLabel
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
    private val key: (AtomRef) -> String,
    private val open: (AtomRef) -> Unit,
) : JPanel(null) {
    private inner class Row(
        val hit: AtomRef,
        val button: AtomChatButton,
    ) {
        val span: IntRange get() = body.rowSpan(hit)
    }

    private val rows = mutableListOf<Row>()
    private var zoom = 0.0
    private var topClip = 0
    var onHover: (AtomRef?) -> Unit = {}
    var onFocus: (Rectangle) -> Unit = {}

    init {
        name = "atoms-chat-strip:${body.path}"
        isOpaque = false
        isFocusable = false
    }

    private var materialized = false

    /**
     * Creates a button for every row; they follow their rows on the next [place]. A page calls this only for the files near
     * the screen, so a long page does not hold a button for every sentence.
     */
    fun materialize() {
        if (materialized) return
        materialized = true
        zoom = 0.0
        for (block in body.blocks) {
            val title = unitTitle(block.entry.unit)
            val noun = atomKindLabel(block.entry.unit.kind).lowercase()
            addRow(AtomRef(block.entry, null), InsightBundle.message("atoms.chat.about.block", noun, title))
            for (item in block.items) {
                addRow(AtomRef(block.entry, item.segment), InsightBundle.message("atoms.chat.about.named.sentence", title))
            }
        }
    }

    private fun addRow(
        hit: AtomRef,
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
                            val span = body.rowSpan(hit)
                            if (e.cause != FocusEvent.Cause.MOUSE_EVENT && !span.isEmpty()) {
                                onFocus(
                                    Rectangle(0, span.first, stripWidth(), minOf(span.last + 1 - span.first, body.firstLineHeight(hit))),
                                )
                            }
                            repaint()
                        }

                        override fun focusLost(e: FocusEvent) = repaint()
                    },
                )
            }
        button.revealed = hit == active
        rows += Row(hit, button)
        add(button)
    }

    /** The row under body pixel [y], which reveals its button; null hides every button without a chat. */
    fun hover(y: Int?) {
        val hit = y?.let { at -> rows.lastOrNull { at in it.span }?.hit }
        for (row in rows) row.button.revealed = hit != null && row.hit == hit || row.hit == active
    }

    /** The shown part's row, whose button stays revealed. */
    var active: AtomRef? = null
        set(value) {
            if (field == value) return
            field = value
            for (row in rows) row.button.revealed = row.hit == value
        }

    /** Every button follows its row on the next [place], as after rows folded or unfolded. */
    fun rowsMoved() {
        zoom = 0.0
    }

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
            val span = row.span
            row.button.isVisible = !span.isEmpty() && body.takesInput(row.hit)
            val top = (span.first * zoom).roundToInt()
            val rowHeight = ((span.last + 1 - span.first) * zoom).roundToInt().coerceAtLeast(0)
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
        private const val STRIP_TRAILING_SPACE = 2
        private const val TEXT_GAP = 4

        fun stripWidth(): Int = JBUI.scale(AtomChatButton.SIZE + STRIP_TRAILING_SPACE)

        /** The button strip and the gap separating it from the text. */
        fun gutterWidth(): Int = JBUI.scale(AtomChatButton.SIZE + STRIP_TRAILING_SPACE + TEXT_GAP)

        /** Below this zoom the rows are too small to point at, and the buttons are hidden. */
        const val MIN_ZOOM = 0.55

        /** Buttons grow with the document only this far, so they stay quiet beside large text. */
        const val MAX_SCALE = 1.25
    }
}
