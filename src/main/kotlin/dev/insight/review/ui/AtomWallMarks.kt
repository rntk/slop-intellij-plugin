package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ThreeStateCheckBox
import dev.insight.InsightBundle
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleState
import javax.swing.JCheckBox
import javax.swing.JPanel
import kotlin.math.roundToInt

/** Live Swing controls aligned with a painted file body. Panning moves the gutter as a unit. */
internal class AtomWallMarks(
    private val path: String,
    private val viewed: AtomFileViewed,
) : JPanel(null) {
    private val stamp = ThreeStateCheckBox().apply {
        isOpaque = false
        size = preferredSize
    }
    private val blocks = mutableMapOf<String, List<Mark>>()
    private var zoom = 0.0
    private var topClip = 0
    var onToggle: (AtomWallBody.Hit) -> Unit = {}
    var onFocus: (Rectangle) -> Unit = {}
    val gutterWidth: Int get() = stamp.width

    init {
        isOpaque = false
        isFocusable = false
    }

    fun addBlock(block: AtomWallBody.Block, titleHeight: Int) {
        val label = unitTitle(block.entry.unit)
        blocks[block.entry.unit.id] =
            buildList {
                add(mark(AtomWallBody.Hit(block.entry, null), block.top, block.textTop, titleHeight, label))
                for (item in block.items) {
                    add(mark(AtomWallBody.Hit(block.entry, item.segment), item.top, item.bottom, stamp.height, item.text.text))
                }
            }
    }

    private fun mark(hit: AtomWallBody.Hit, top: Int, bottom: Int, iconRowHeight: Int, label: String): Mark =
        Mark(hit, top, bottom, (iconRowHeight - stamp.height) / 2, label).also {
            it.sync()
            add(it)
        }

    fun sync(hit: AtomWallBody.Hit) {
        blocks[hit.entry.unit.id].orEmpty().forEach {
            if (hit.segment == null || it.hit.segment == null || hit.segment == it.hit.segment) it.sync()
        }
    }

    fun place(bounds: Rectangle, zoom: Double, topClip: Int) {
        this.topClip = topClip.coerceIn(0, bounds.height)
        setBounds(bounds)
        if (this.zoom != zoom) {
            this.zoom = zoom
            for (block in blocks.values) {
                for (mark in block) {
                    val y = (mark.top * zoom).roundToInt()
                    mark.setBounds(0, y, bounds.width, ((mark.bottom * zoom).roundToInt() - y).coerceAtLeast(1))
                }
            }
        }
    }

    override fun contains(x: Int, y: Int): Boolean = y >= topClip && super.contains(x, y)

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
        val hit: AtomWallBody.Hit,
        val top: Int,
        val bottom: Int,
        private val iconOffset: Int,
        label: String,
    ) : JCheckBox() {
        private var viewedState: Boolean? = false

        init {
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            getAccessibleContext().accessibleName = InsightBundle.message("atoms.viewed.accessible", label, path)
            addActionListener { onToggle(hit) }
            addFocusListener(
                object : FocusAdapter() {
                    override fun focusGained(e: FocusEvent) {
                        if (e.cause != FocusEvent.Cause.MOUSE_EVENT) {
                            onFocus(Rectangle(0, top, gutterWidth, bottom - top))
                        }
                        repaint()
                    }

                    override fun focusLost(e: FocusEvent) = repaint()
                },
            )
        }

        fun sync() {
            val wasMixed = viewedState == null
            viewedState = viewed.viewed(hit.entry, hit.segment)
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
                icon.scale(zoom, zoom)
                icon.translate(0, iconOffset)
                stamp.state =
                    when (viewedState) {
                        true -> ThreeStateCheckBox.State.SELECTED
                        false -> ThreeStateCheckBox.State.NOT_SELECTED
                        null -> ThreeStateCheckBox.State.DONT_CARE
                    }
                stamp.paint(icon)
                if (hasFocus()) {
                    icon.color = JBUI.CurrentTheme.Focus.focusColor()
                    icon.drawRect(0, 0, stamp.width - 1, stamp.height - 1)
                }
            } finally {
                icon.dispose()
            }
        }
    }
}
