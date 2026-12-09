package dev.insight.review.ui

import java.awt.Dimension
import javax.swing.JTextArea
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.DefaultCaret
import javax.swing.text.Document
import javax.swing.text.JTextComponent
import javax.swing.text.View
import kotlin.math.ceil

/**
 * Measures at the intended wrap width without repeatedly changing the live view's layout during painting. A null wrap width
 * measures the text unwrapped, on as few lines as its own line breaks allow.
 */
internal class WrappedTextMeasurement(
    private val component: JTextComponent,
    private var wrapWidth: Int?,
) {
    private var measuredSize: Dimension? = null
    private val listener =
        object : DocumentListener {
            override fun insertUpdate(event: DocumentEvent) {
                measuredSize = null
            }

            override fun removeUpdate(event: DocumentEvent) {
                measuredSize = null
            }

            override fun changedUpdate(event: DocumentEvent) {
                measuredSize = null
            }
        }

    init {
        component.document.addDocumentListener(listener)
        component.addPropertyChangeListener { event ->
            when (event.propertyName) {
                "document" -> {
                    (event.oldValue as? Document)?.removeDocumentListener(listener)
                    (event.newValue as? Document)?.addDocumentListener(listener)
                    measuredSize = null
                }
                "font", "border", "margin", "UI", "graphicsConfiguration", "componentOrientation",
                "lineWrap", "wrapStyleWord", "tabSize",
                -> measuredSize = null
            }
        }
    }

    fun wrapAt(width: Int) {
        if (wrapWidth == width) return
        wrapWidth = width
        measuredSize = null
    }

    fun preferredSize(): Dimension? {
        measuredSize?.let { return Dimension(it) }
        val insets = component.insets
        val root = component.ui?.getRootView(component) ?: return null
        // Painting uses the allocated width, which can differ from wrapWidth. Remeasuring on every preferred-size
        // query makes the view alternate between the two widths and schedule another layout/repaint indefinitely.
        // Unwrapped text keeps a pixel of slack so rounding never pushes its last word onto a second line.
        val width = wrapWidth ?: (ceil(root.getPreferredSpan(View.X_AXIS).toDouble()).toInt() + insets.left + insets.right + 1)
        root.setSize((width - insets.left - insets.right).coerceAtLeast(1).toFloat(), Int.MAX_VALUE.toFloat())
        val measured = Dimension(width, ceil(root.getPreferredSpan(View.Y_AXIS).toDouble()).toInt() + insets.top + insets.bottom)
        measuredSize = measured
        return Dimension(measured)
    }
}

/**
 * Measures its height at a fixed wrap width. A plain wrapping text area measures at its current width, which nested
 * layouts can briefly make tiny, wrapping every character onto its own line.
 */
internal class WrappedText(
    value: String,
    private var wrapWidth: Int,
) : JTextArea() {
    private var measurement: WrappedTextMeasurement? = null

    init {
        // These read-only labels measure the full content width. BasicTextUI otherwise reserves a pixel for the caret
        // during painting, making the wrapped view alternate widths and request another layout on every repaint.
        putClientProperty("caretWidth", 0)
        // Setting text must never scroll an enclosing viewport to bring an off-screen note into view.
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
        text = value
    }

    /** Updates the wrap width, e.g. when a host card is resized. */
    fun wrapAt(width: Int) {
        val target = width.coerceAtLeast(1)
        if (wrapWidth == target) return
        wrapWidth = target
        measurement?.wrapAt(target)
    }

    override fun getPreferredSize(): Dimension {
        val measure = measurement ?: WrappedTextMeasurement(this, wrapWidth).also { measurement = it }
        return measure.preferredSize() ?: super.getPreferredSize()
    }

    override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)
}
