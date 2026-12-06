package dev.insight.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import java.awt.Color
import javax.swing.JLabel

/** Plugin accent; themes can override it with the `InsightWorkbench.accent` key, otherwise the light/dark pair applies. */
val accent: Color = JBColor.namedColor("InsightWorkbench.accent", JBColor(Color(91, 91, 214), Color(156, 156, 255)))

/** A bold heading in a semantic IDE heading font (follows the IDE font size, custom font and UI scale). */
fun heading(
    text: String,
    font: JBFont = JBFont.h1(),
) = JLabel(text).apply {
    this.font = font.asBold()
}
