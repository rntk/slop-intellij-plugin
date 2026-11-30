package dev.insight.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/** Plugin accent; themes can override it with the `InsightWorkbench.accent` key, otherwise the light/dark pair applies. */
val accent: Color = JBColor.namedColor("InsightWorkbench.accent", JBColor(Color(91, 91, 214), Color(156, 156, 255)))

/** A bold heading in a semantic IDE heading font (follows the IDE font size, custom font and UI scale). */
fun heading(text: String, font: JBFont = JBFont.h1()) = JLabel(text).apply {
    this.font = font.asBold()
}

fun card(title: String, content: JComponent): JPanel = JPanel(BorderLayout(0, JBUI.scale(12))).apply {
    border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border()), JBUI.Borders.empty(16))
    add(heading(title, JBFont.h2()), BorderLayout.NORTH)
    add(content, BorderLayout.CENTER)
}
