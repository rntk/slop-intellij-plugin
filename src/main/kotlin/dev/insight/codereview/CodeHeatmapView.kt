package dev.insight.codereview

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import dev.insight.agent.ChatTool
import dev.insight.agent.projectContextTools
import dev.insight.decisions.DecisionFn
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.prompts.Prompts
import dev.insight.review.ui.PillButton
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredDecisions
import dev.insight.settings.configuredPrompts
import dev.insight.ui.firstFocus
import dev.insight.ui.moveDownTo
import java.awt.BorderLayout
import javax.swing.JPanel

internal val HEATMAP_LABELS =
    HeatLabels(
        id = "code-heatmap",
        title = "Code heatmap",
        action = "Ask",
        nothingAsked = "Ask something first.",
        progressTitle = "Scoring code for the heatmap",
        exportTooltip = "Copy or save the blocks at or above the threshold, with their code, to give to a code agent as context",
    )

/**
 * Code heatmap: scores every block of the shown files against a free-form query with the Decisions API and shows the
 * answers over the source on a [HeatBoard].
 */
internal class CodeHeatmapView(
    project: Project?,
    decisions: suspend () -> DecisionFn? = { configuredDecisions() },
    openAt: (path: String, absolutePath: String, line: Int) -> Unit = { path, absolutePath, line ->
        openHeatSource(project, path, absolutePath, line)
    },
    completion: suspend () -> CompletionFn? = { ChatSettings.getInstance().deferredCompletion() },
    chatTools: () -> List<ChatTool> = { project?.let(::projectContextTools).orEmpty() },
    /** Read at each ask, so that the scoring it starts uses one snapshot. */
    private val prompts: () -> Prompts = ::configuredPrompts,
) : Disposable {
    internal val board =
        HeatBoard(project, HEATMAP_LABELS, decisions, completion, chatTools, openAt, onStatus = ::updateAskButton)
            .also { Disposer.register(this, it) }
    val component: JPanel get() = board.component
    internal val files: List<HeatFile> get() = board.run.files

    internal val queryField =
        JBTextField().apply {
            name = "code-heatmap-query"
            emptyText.text = "What are you looking for? e.g. Where are retries handled?"
            toolTipText = "A question or description; every block is scored by how likely it is what you look for"
            addActionListener {
                askOrStop()
                if (text.isNotBlank()) board.results()?.requestFocusInWindow()
            }
            moveDownTo { board.shownDocument() }
        }

    private val askButton = PillButton("Ask", "code-heatmap-ask", "Score every block against the query", primary = true) { askOrStop() }

    init {
        val header =
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                border = heatHeaderBorder()
                add(heatQueryRow(queryField, askButton), BorderLayout.NORTH)
                add(board.controls(), BorderLayout.CENTER)
            }
        component.add(header, BorderLayout.NORTH)
        component.firstFocus { board.results() ?: queryField }
        board.render()
    }

    fun setLoading(message: String) = board.setLoading(message)

    fun setError(message: String) = board.setError(message)

    /** Shows [files]; scores already known for the query carry over to every unchanged block. */
    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
    ) = board.updateFiles(files, scopeLabel, targetLines, targetName)

    /** Cancels extraction and scoring, for when the view is hidden but kept. */
    fun stop() = board.stop()

    internal fun isRunning() = board.run.isRunning

    private fun askOrStop() {
        if (!board.stopScoring()) ask(queryField.text)
    }

    /** Scores every block not yet scored for [query]; the heat fills in as each request returns. */
    internal fun ask(query: String) {
        if (board.run.isLoading) {
            board.say("Still loading files in scope…")
            return
        }
        val ask = heatmapAsk(query, prompts())
        if (ask == null) {
            board.say("Type what you are looking for first.")
            return
        }
        if (queryField.text != ask.query) queryField.text = ask.query
        board.start(ask)
    }

    private fun updateAskButton() {
        askButton.text = if (isRunning()) "Stop" else "Ask"
        askButton.isEnabled = isRunning() || board.run.hasBlocks
    }

    override fun dispose() = Unit
}
