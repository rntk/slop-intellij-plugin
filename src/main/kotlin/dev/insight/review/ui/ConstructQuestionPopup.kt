package dev.insight.review.ui

import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.constructs.normalizeRankQuestion
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Shows a one-line question popup prefilled with [initial] at [at], or centred in [centerIn] without one; Enter submits
 * a non-blank question.
 */
internal fun promptQuestion(
    title: String,
    hint: String,
    initial: String,
    at: RelativePoint?,
    centerIn: JComponent,
    onSubmit: (String) -> Unit,
) {
    val field =
        JBTextField(initial, 42).apply {
            emptyText.text = hint
            selectAll()
        }
    val panel =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(8)
            add(field, BorderLayout.CENTER)
            add(
                JBLabel("Enter to ask · Esc to cancel").apply {
                    foreground = UIUtil.getContextHelpForeground()
                    font = JBUI.Fonts.smallFont()
                },
                BorderLayout.SOUTH,
            )
        }
    val popup =
        JBPopupFactory
            .getInstance()
            .createComponentPopupBuilder(panel, field)
            .setTitle(title)
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(true)
            .setCancelOnClickOutside(true)
            .createPopup()
    field.addActionListener {
        val question = normalizeRankQuestion(field.text)
        if (question.isEmpty()) return@addActionListener
        popup.closeOk(null)
        onSubmit(question)
    }
    if (at != null) popup.show(at) else popup.showInCenterOf(centerIn)
}
