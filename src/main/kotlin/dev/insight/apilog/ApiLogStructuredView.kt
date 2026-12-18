package dev.insight.apilog

import com.google.gson.JsonElement
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.insight.ui.accessibleAs
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingUtilities

/** Native, theme-aware foldable blocks. Children are built on first expansion. */
internal class ApiLogStructuredView : JPanel(BorderLayout()) {
    private val content = column()

    init {
        add(JBScrollPane(content), BorderLayout.CENTER)
    }

    fun show(value: JsonElement?) {
        content.removeAll()
        if (value != null) {
            val record = ApiLogValue("Exchange", value)
            record.children().forEach { content.add(block(it)) }
        }
        content.revalidate()
        content.repaint()
    }

    private fun block(value: ApiLogValue): JPanel =
        object : JPanel(BorderLayout()) {
            override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
        }.apply {
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.empty(3, 8)
            if (value.expandable) {
                val toggle =
                    JToggleButton("▶ ${value.title}").apply {
                        horizontalAlignment = JToggleButton.LEFT
                        isFocusPainted = true
                        installToggleKeys(this)
                    }
                add(toggle, BorderLayout.NORTH)
                var children: JPanel? = null
                toggle.addActionListener {
                    toggle.text = (if (toggle.isSelected) "▼ " else "▶ ") + value.title
                    if (toggle.isSelected && children == null) {
                        children =
                            column().apply {
                                value.children().forEach { add(block(it)) }
                                if (componentCount == 0) add(JBLabel("(empty)"))
                            }
                        add(children, BorderLayout.CENTER)
                    }
                    children?.isVisible = toggle.isSelected
                    revalidate()
                    repaint()
                }
            } else {
                val keyLabel = JBLabel(value.key)
                val valueArea =
                    JBTextArea(value.text).apply {
                        accessibleAs(value.key)
                        isEditable = false
                        lineWrap = true
                        wrapStyleWord = true
                        border = JBUI.Borders.empty(4)
                        caretPosition = 0
                    }
                keyLabel.labelFor = valueArea
                add(keyLabel, BorderLayout.NORTH)
                add(valueArea, BorderLayout.CENTER)
            }
        }

    private fun installToggleKeys(toggle: JToggleButton) {
        fun bind(
            key: Int,
            id: String,
            action: () -> Unit,
        ) {
            toggle.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            toggle.actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = action()
                },
            )
        }

        fun visibleToggles(): List<JToggleButton> {
            val result = mutableListOf<JToggleButton>()

            fun collect(c: Container) {
                for (child in c.components) {
                    if (!child.isVisible) continue
                    when (child) {
                        is JToggleButton -> result += child
                        is Container -> collect(child)
                    }
                }
            }
            collect(content)
            return result
        }

        fun focusToggle(target: JToggleButton?) {
            target ?: return
            target.requestFocusInWindow()
            val bounds = SwingUtilities.convertRectangle(target.parent ?: content, target.bounds, content)
            content.scrollRectToVisible(bounds)
        }

        fun pageStep(): Int {
            val vp = SwingUtilities.getAncestorOfClass(JViewport::class.java, content) as? JViewport ?: return 5
            return (vp.extentSize.height / JBUI.scale(28)).coerceAtLeast(1)
        }
        bind(KeyEvent.VK_ENTER, "apilog-toggle-enter") { toggle.doClick() }
        bind(KeyEvent.VK_LEFT, "apilog-toggle-collapse") { if (toggle.isSelected) toggle.doClick() }
        bind(KeyEvent.VK_RIGHT, "apilog-toggle-expand") { if (!toggle.isSelected) toggle.doClick() }
        bind(KeyEvent.VK_UP, "apilog-toggle-up") {
            val list = visibleToggles()
            val idx = list.indexOf(toggle)
            if (idx > 0) focusToggle(list[idx - 1])
        }
        bind(KeyEvent.VK_DOWN, "apilog-toggle-down") {
            val list = visibleToggles()
            val idx = list.indexOf(toggle)
            if (idx >= 0 && idx + 1 < list.size) focusToggle(list[idx + 1])
        }
        bind(KeyEvent.VK_PAGE_UP, "apilog-toggle-page-up") {
            val list = visibleToggles()
            val idx = list.indexOf(toggle)
            if (idx >= 0) focusToggle(list[(idx - pageStep()).coerceAtLeast(0)])
        }
        bind(KeyEvent.VK_PAGE_DOWN, "apilog-toggle-page-down") {
            val list = visibleToggles()
            val idx = list.indexOf(toggle)
            if (idx >= 0) focusToggle(list[(idx + pageStep()).coerceAtMost(list.lastIndex)])
        }
        bind(KeyEvent.VK_HOME, "apilog-toggle-home") { focusToggle(visibleToggles().firstOrNull()) }
        bind(KeyEvent.VK_END, "apilog-toggle-end") { focusToggle(visibleToggles().lastOrNull()) }
    }

    private fun column() =
        object : JPanel(), Scrollable {
            override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

            override fun getPreferredScrollableViewportSize() = preferredSize

            override fun getScrollableTracksViewportWidth() = true

            override fun getScrollableTracksViewportHeight() = false

            override fun getScrollableUnitIncrement(
                rect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = JBUI.scale(20)

            override fun getScrollableBlockIncrement(
                rect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = rect.height
        }.apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = Component.LEFT_ALIGNMENT
        }
}
