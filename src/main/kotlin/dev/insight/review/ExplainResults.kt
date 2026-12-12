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
    /** Written for an earlier revision of the files, so it may no longer match them. */
    val stale: Boolean = false,
)

/** The explanation an Explain run is writing or wrote last, apart from the review chat (EDT). */
internal class ExplainResults {
    var result: ExplainResult? = null
        private set
    private var revision = -1

    /** The result, marked [ExplainResult.stale] once the review has moved past the revision it explained. */
    fun resultAt(current: Int): ExplainResult? = result?.let { if (!it.running && revision != current) it.copy(stale = true) else it }

    val running: Boolean get() = result?.running == true

    /** An Explain run for [heading] started on the review's [revision]. */
    fun start(
        heading: String,
        revision: Int,
    ) {
        this.revision = revision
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
        val heading = if (result.stale) "${result.heading}\n$STALE_EXPLANATION" else result.heading
        add(text(heading), BorderLayout.NORTH)
        add(text(result.text), BorderLayout.CENTER)
    }

private const val STALE_EXPLANATION = "(The files changed since this was written; explain again for the current version.)"
