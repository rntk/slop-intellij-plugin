package dev.insight.review

import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JPanel

/** The latest explanation, under the [heading] of what it explains; it stays in the review canvas until the next one. */
internal data class ExplainResult(
    val heading: String,
    val text: String,
    val running: Boolean,
)

/** The explanation an Explain run is writing or wrote last, apart from the review chat (EDT). */
internal class ExplainResults {
    var result: ExplainResult? = null
        private set

    val running: Boolean get() = result?.running == true

    /** An Explain run for [heading] started. */
    fun start(heading: String) {
        result = ExplainResult(heading, "Explaining… The result will appear here when finished.", running = true)
    }

    /** The run for the current heading ended with [text], blank when it returned nothing. */
    fun finish(text: String?) {
        val heading = result?.heading ?: return
        result =
            ExplainResult(heading, text?.takeIf { it.isNotBlank() } ?: "No explanation was returned. Try Explain again.", running = false)
    }
}

internal fun explanationCard(result: ExplainResult): JPanel =
    JPanel(BorderLayout(0, JBUI.scale(12))).apply {
        border = JBUI.Borders.empty(12)

        fun text(value: String) =
            JBTextArea(value).apply {
                isEditable = false
                isOpaque = false
                lineWrap = true
                wrapStyleWord = true
                columns = 80
                caretPosition = 0
            }
        add(text(result.heading), BorderLayout.NORTH)
        add(text(result.text), BorderLayout.CENTER)
    }
