package dev.insight.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.JBUI.CurrentTheme
import java.awt.AWTKeyStroke
import java.awt.BasicStroke
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.RenderingHints
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.geom.RoundRectangle2D
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.JComponent
import javax.swing.border.Border

/**
 * Keeps Ctrl+Tab / Ctrl+Shift+Tab focus traversal while letting the component handle plain Tab / Shift+Tab itself.
 */
internal fun <T : JComponent> T.useCtrlTabTraversal(): T =
    apply {
        setFocusTraversalKeys(
            KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS,
            setOf(AWTKeyStroke.getAWTKeyStroke(KeyEvent.VK_TAB, InputEvent.CTRL_DOWN_MASK)),
        )
        setFocusTraversalKeys(
            KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS,
            setOf(AWTKeyStroke.getAWTKeyStroke(KeyEvent.VK_TAB, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK)),
        )
    }

/**
 * Makes a custom-drawn control reachable with Tab and operable from the keyboard without changing mouse behaviour:
 * the component stays focusable, but [JComponent.setRequestFocusEnabled] is off, so a mouse click does not pull focus
 * away from the editor or canvas. Repaints on focus changes so a painted focus ring can follow [paintFocusRing].
 */
internal fun <T : JComponent> T.keyboardReachable(): T =
    apply {
        isFocusable = true
        isRequestFocusEnabled = false
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = repaint()

                override fun focusLost(e: FocusEvent) = repaint()
            },
        )
    }

/** Strokes a rounded focus ring inside [c] when it has keyboard focus; for controls that paint themselves. */
internal fun paintFocusRing(
    g: Graphics,
    c: JComponent,
    arc: Int = 10,
) {
    if (!c.hasFocus()) return
    val g2 = g.create() as Graphics2D
    try {
        UISettings.setupAntialiasing(g2)
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = CurrentTheme.Focus.focusColor()
        g2.stroke = BasicStroke(JBUIScale.scale(1.5f))
        val arcSize = JBUI.scale(arc).toDouble()
        g2.draw(RoundRectangle2D.Double(1.0, 1.0, c.width - 2.0, c.height - 2.0, arcSize, arcSize))
    } finally {
        g2.dispose()
    }
}

/**
 * Keeps [delegate]'s insets and painting, and strokes a focus ring over them while the component has focus. It is
 * installed only while focused, so it never changes layout.
 */
internal class FocusRingBorder(
    private val delegate: Border?,
) : Border {
    override fun paintBorder(
        c: Component,
        g: Graphics,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        delegate?.paintBorder(c, g, x, y, width, height)
        if (c !is JComponent) return
        val ringGraphics = g.create(x, y, width, height)
        try {
            paintFocusRing(ringGraphics, c, 4)
        } finally {
            ringGraphics.dispose()
        }
    }

    override fun getBorderInsets(c: Component) = delegate?.getBorderInsets(c) ?: JBUI.emptyInsets()

    override fun isBorderOpaque(): Boolean = delegate?.isBorderOpaque ?: false
}

/** Shows a focus ring on a plain component (such as a clickable label) only while it has keyboard focus. */
internal fun <T : JComponent> T.showFocusRing(): T =
    apply {
        var saved: Border? = null
        var ringed = false
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (ringed) return
                    saved = border
                    ringed = true
                    border = FocusRingBorder(saved)
                }

                override fun focusLost(e: FocusEvent) {
                    if (!ringed) return
                    ringed = false
                    border = saved
                    saved = null
                }
            },
        )
    }

/** Sets the accessible name, and the description when given, that screen readers announce for a custom-painted component. */
internal fun <T : JComponent> T.accessibleAs(
    name: String,
    description: String? = null,
): T =
    apply {
        val context = accessibleContext ?: return@apply
        context.accessibleName = name
        if (description != null) context.accessibleDescription = description
    }

/**
 * A custom-painted [JComponent] that, unlike [javax.swing.JPanel] or [javax.swing.JLabel], has an accessible context of
 * its own (a plain [JComponent] has none), so [accessibleAs] can give it a name and description.
 */
internal open class AccessibleCanvas : JComponent() {
    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext =
                object : AccessibleJComponent() {
                    override fun getAccessibleRole(): AccessibleRole = AccessibleRole.CANVAS
                }
        }
        return accessibleContext
    }
}
