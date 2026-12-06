package dev.insight.review.ui

import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import dev.insight.review.SummaryNode
import dev.insight.review.entryLabel
import java.awt.Component
import javax.swing.JComponent

internal enum class ResummaryDestination(
    val confirmation: String,
) {
    VERSION("The result opens as a new summary version."),
    TOPICS("The result replaces the selected topic summaries in this review."),
}

/** Collects optional instructions and explains where regenerated summaries are saved. */
internal class ResummaryDialog(
    parent: Component,
    node: SummaryNode,
    recursive: Boolean,
    destination: ResummaryDestination,
) : DialogWrapper(parent, false) {
    private val text =
        JBTextArea(6, 60).apply {
            name = "resummary-instructions"
            lineWrap = true
            wrapStyleWord = true
            emptyText.text = "Optional custom instructions, e.g. focus on error handling"
        }
    val instructions: String get() = text.text.trim()

    private val confirmation = destination.confirmation
    private val heading = node.entryLabel
    private val description =
        if (recursive && destination == ResummaryDestination.TOPICS) {
            "Regenerate this topic and every subtopic beneath it, keeping existing file summaries."
        } else if (recursive) {
            "Regenerate this entry and every entry beneath it."
        } else {
            "Regenerate this entry using existing child summaries where available."
        }

    init {
        title = if (recursive) "Resummarize All" else "Resummarize"
        setOKButtonText(title)
        init()
    }

    override fun createCenterPanel(): JComponent =
        panel {
            row { label(heading) }
            row { label(description) }
            row { label(confirmation) }
            row { label("Custom instructions (optional):") }
            row { scrollCell(text).align(Align.FILL) }.resizableRow()
        }

    override fun getDimensionServiceKey(): String = "Insight.ResummaryDialog"

    override fun getPreferredFocusedComponent(): JComponent = text
}
