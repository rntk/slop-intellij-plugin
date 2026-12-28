package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField

/**
 * The Tree view's controls: the level [selector], when there are levels, and a path [field] whose file [navigate] opens; it
 * returns false when the tree has no such path.
 */
internal fun summaryTreeControls(
    field: JTextField,
    controlFont: Font,
    selector: JComboBox<Int>?,
    navigate: (path: String, withSource: Boolean) -> Boolean,
): JComponent =
    JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
        name = "summary-tree-controls"
        isOpaque = false
        val leading =
            JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                if (selector != null) {
                    add(
                        JLabel("Level").apply {
                            font = controlFont
                            labelFor = selector
                        },
                    )
                    add(selector.apply { font = controlFont })
                }
                add(
                    JLabel("Navigate").apply {
                        font = controlFont
                        labelFor = field
                    },
                )
            }
        add(leading, BorderLayout.WEST)
        val status =
            JLabel().apply {
                font = controlFont
                foreground = UIUtil.getContextHelpForeground()
                isVisible = false
            }

        fun go(withSource: Boolean) {
            val found = navigate(field.text, withSource)
            status.text = if (found) "" else "Path not found in this tree"
            status.isVisible = !found
            revalidate()
            repaint()
        }
        add(
            field.apply {
                name = "summary-tree-navigate"
                font = controlFont
                columns = 12
                minimumSize = Dimension(JBUI.scale(80), preferredSize.height)
                toolTipText = "Paste a relative or absolute file path"
                addActionListener { go(false) }
            },
            BorderLayout.CENTER,
        )
        add(
            JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                add(
                    JButton("Unfold").apply {
                        name = "summary-tree-navigate-unfold"
                        font = controlFont
                        addActionListener { go(false) }
                    },
                )
                add(
                    JButton("Unfold source/diff").apply {
                        name = "summary-tree-navigate-source"
                        font = controlFont
                        addActionListener { go(true) }
                    },
                )
            },
            BorderLayout.EAST,
        )
        add(status, BorderLayout.SOUTH)
    }
