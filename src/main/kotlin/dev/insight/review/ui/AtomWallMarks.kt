package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ThreeStateCheckBox
import dev.insight.InsightBundle
import dev.insight.review.atoms.AtomRef
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Rectangle2D
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleState
import javax.swing.JCheckBox
import javax.swing.JPanel
import kotlin.math.roundToInt

/** Shared tri-state painting, tooltip, accessibility, and keyboard-focus behavior for Atoms viewed checkboxes. */
internal abstract class AtomMarkCheckBox : JCheckBox() {
    private var viewedState: Boolean? = false

    protected abstract val markStamp: ThreeStateCheckBox
    protected abstract val paintScale: Double
    protected abstract val paintOffsetY: Double

    /** How opaque the box is painted, as while its row folds away. */
    protected open val paintAlpha: Double get() = 1.0

    protected abstract fun readViewedState(): Boolean?

    protected open fun onKeyboardFocus() {}

    init {
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (e.cause != FocusEvent.Cause.MOUSE_EVENT) onKeyboardFocus()
                    repaint()
                }

                override fun focusLost(e: FocusEvent) = repaint()
            },
        )
    }

    fun sync() {
        val wasMixed = viewedState == null
        viewedState = readViewedState()
        isSelected = viewedState == true
        val mixed = viewedState == null
        if (mixed != wasMixed) {
            getAccessibleContext().firePropertyChange(
                AccessibleContext.ACCESSIBLE_STATE_PROPERTY,
                AccessibleState.INDETERMINATE.takeIf { wasMixed },
                AccessibleState.INDETERMINATE.takeIf { mixed },
            )
        }
        toolTipText = InsightBundle.message(if (isSelected) "atoms.mark.unviewed" else "atoms.mark.viewed")
        repaint()
    }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext =
                object : AccessibleJCheckBox() {
                    override fun getAccessibleStateSet() =
                        super.getAccessibleStateSet().apply {
                            if (viewedState == null) add(AccessibleState.INDETERMINATE)
                        }
                }
        }
        return accessibleContext
    }

    override fun paintComponent(g: Graphics) {
        val icon = g.create() as Graphics2D
        try {
            val alpha = paintAlpha.coerceIn(0.0, 1.0)
            if (alpha < 1.0) {
                icon.composite =
                    java.awt.AlphaComposite.SrcOver
                        .derive(alpha.toFloat())
            }
            icon.scale(paintScale, paintScale)
            icon.translate(0.0, paintOffsetY)
            markStamp.state =
                when (viewedState) {
                    true -> ThreeStateCheckBox.State.SELECTED
                    false -> ThreeStateCheckBox.State.NOT_SELECTED
                    null -> ThreeStateCheckBox.State.DONT_CARE
                }
            markStamp.paint(icon)
            if (hasFocus()) {
                icon.color = JBUI.CurrentTheme.Focus.focusColor()
                icon.drawRect(0, 0, markStamp.width - 1, markStamp.height - 1)
            }
        } finally {
            icon.dispose()
        }
    }
}

/** Live Swing controls aligned with a painted file body. Panning moves the gutter as a unit. */
internal class AtomWallMarks(
    private val path: String,
    private val viewed: AtomFileViewed,
) : JPanel(null) {
    private val stamp =
        ThreeStateCheckBox().apply {
            isOpaque = false
            size = preferredSize
        }
    private val blocks = LinkedHashMap<String, List<Mark>>()
    private var zoom = 0.0
    private var topClip = 0

    /** Where each row's checkbox goes and whether it takes input; set by the body that owns this gutter. */
    private var body: AtomWallBody? = null
    var onToggle: (AtomRef) -> Unit = {}
    var onHover: (AtomRef?) -> Unit = {}
    var onFocus: (Rectangle) -> Unit = {}
    val gutterWidth: Int get() = stamp.width
    val iconHeight: Int get() = stamp.height

    init {
        isOpaque = false
        isFocusable = false
    }

    /** Blocks whose checkboxes are not created yet; see [materialize]. */
    private val pending = mutableListOf<Pair<AtomWallBody.Block, Int>>()

    /** Registers [block]'s rows; their checkboxes are created by [materialize]. */
    fun addBlock(
        block: AtomWallBody.Block,
        titleRowHeight: Int,
        body: AtomWallBody,
    ) {
        this.body = body
        pending += block to titleRowHeight
    }

    /**
     * Creates the checkboxes of every registered row; they follow their rows on the next [place]. A page calls this only for
     * the files near the screen, so a long page does not hold a checkbox for every sentence.
     */
    fun materialize() {
        if (pending.isEmpty()) return
        val todo = pending.toList()
        pending.clear()
        zoom = 0.0
        for ((block, titleRowHeight) in todo) {
            val label = unitTitle(block.entry.unit)
            blocks[block.entry.unit.id] =
                buildList {
                    add(mark(AtomRef(block.entry, null), titleRowHeight, label))
                    for (item in block.items) {
                        add(mark(AtomRef(block.entry, item.segment), stamp.height, item.value))
                    }
                }
        }
    }

    /** The checkbox of [unitId]'s row for [segment] (null for the unit's heading), once [materialize] created it. */
    fun markOf(
        unitId: String,
        segment: Int?,
    ): JCheckBox? = blocks[unitId]?.firstOrNull { it.hit.segment == segment }

    private fun mark(
        hit: AtomRef,
        iconRowHeight: Int,
        label: String,
    ): Mark =
        Mark(hit, (iconRowHeight - stamp.height) / 2, label).also {
            it.sync()
            add(it)
        }

    fun sync(hit: AtomRef) {
        blocks[hit.entry.unit.id].orEmpty().forEach {
            if (hit.segment == null || it.hit.segment == null || hit.segment == it.hit.segment) it.sync()
        }
    }

    fun syncAll() {
        blocks.values.forEach { block -> block.forEach { it.sync() } }
    }

    /** Every checkbox follows its row on the next [place], as after rows folded or unfolded. */
    fun rowsMoved() {
        zoom = 0.0
    }

    /** The row of checkbox [mark], if it is one of this gutter's. */
    fun hitOf(mark: java.awt.Component): AtomRef? = (mark as? Mark)?.takeIf { it.parent === this }?.hit

    /** The checkboxes in reading order that can take focus now. */
    fun focusable(): List<JCheckBox> = blocks.values.flatten().filter { it.isVisible }

    fun place(
        bounds: Rectangle,
        zoom: Double,
        topClip: Int,
    ) {
        this.topClip = topClip.coerceIn(0, bounds.height)
        setBounds(bounds)
        if (this.zoom != zoom) {
            this.zoom = zoom
            for (block in blocks.values) {
                for (mark in block) {
                    val span = mark.span()
                    val y = (span.first * zoom).roundToInt()
                    mark.setBounds(0, y, bounds.width, (((span.last + 1) * zoom).roundToInt() - y).coerceAtLeast(1))
                    mark.isVisible = !span.isEmpty() && body?.takesInput(mark.hit) != false
                }
            }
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

    private inner class Mark(
        val hit: AtomRef,
        private val iconOffset: Int,
        label: String,
    ) : AtomMarkCheckBox() {
        override val markStamp: ThreeStateCheckBox get() = stamp
        override val paintScale: Double get() = zoom
        override val paintOffsetY: Double get() = iconOffset.toDouble()
        override val paintAlpha: Double get() = body?.rowAlpha(hit) ?: 1.0

        fun span(): IntRange = body?.rowSpan(hit) ?: IntRange.EMPTY

        init {
            getAccessibleContext().accessibleName = InsightBundle.message("atoms.viewed.accessible", label, path)
            addActionListener { onToggle(hit) }
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) = onHover(hit)

                    override fun mouseExited(e: MouseEvent) = onHover(null)
                },
            )
        }

        override fun readViewedState(): Boolean? = viewed.viewed(hit.entry, hit.segment)

        override fun onKeyboardFocus() {
            val span = span()
            if (!span.isEmpty()) onFocus(Rectangle(0, span.first, gutterWidth, span.last + 1 - span.first))
        }
    }
}

/** Whole-file tri-state viewed checkbox overlaid at the start of a section's sticky header. */
internal class AtomFileMark(
    val path: String,
    private val state: () -> Boolean?,
) : AtomMarkCheckBox() {
    private val stamp =
        ThreeStateCheckBox().apply {
            isOpaque = false
            size = preferredSize
        }
    private var scale = 1.0
    private var headerHeight = stamp.height

    override val markStamp: ThreeStateCheckBox get() = stamp
    override val paintScale: Double get() = scale
    override val paintOffsetY: Double get() = (headerHeight - stamp.height) / 2.0

    var onToggle: () -> Unit = {}
    var onHover: (Boolean) -> Unit = {}
    var onFocus: () -> Unit = {}
    val markWidth: Int get() = stamp.width

    init {
        name = "atoms-file-viewed:$path"
        getAccessibleContext().accessibleName = InsightBundle.message("atoms.viewed.file.accessible", path)
        addActionListener { onToggle() }
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) = onHover(true)

                override fun mouseExited(e: MouseEvent) = onHover(false)
            },
        )
    }

    override fun readViewedState(): Boolean? = state()

    override fun onKeyboardFocus() = onFocus()

    fun place(
        area: Rectangle2D.Double?,
        headerHeight: Int,
    ) {
        if (area == null) {
            isVisible = false
            setBounds(0, 0, 0, 0)
            return
        }
        isVisible = true
        scale = area.height / headerHeight
        this.headerHeight = headerHeight
        setBounds(
            (area.x + JBUI.scale(8) * scale).roundToInt(),
            area.y.roundToInt(),
            (stamp.width * scale).roundToInt().coerceAtLeast(1),
            area.height.roundToInt().coerceAtLeast(1),
        )
    }
}
