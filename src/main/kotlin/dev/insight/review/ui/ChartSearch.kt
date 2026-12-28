package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.UIUtil
import dev.insight.core.launchEntered
import dev.insight.model.ReviewSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

private val LOG = logger<ChartSearchRunner>()

/** Runs the Charts page's searches and records their progress and result in [presentation]'s view state. */
internal class ChartSearchRunner(
    private val presentation: ChartsPresentation,
    private val actions: ChartSearchActions,
    /** The revision of the review shown now, null when no chart is open; a result of another one is stale. */
    private val currentRevision: () -> Int?,
    /** Whether a chart with the search is open to show how a search ended. */
    private val anyOpen: () -> Boolean,
    /** Rebuilds the open charts with the search, or the given one when none is open. */
    private val refresh: (ChartType) -> Unit,
) {
    private val view get() = presentation.view

    /** Searches for [query] among [files], the review's files at [revision], asked for on [chart]. */
    fun run(
        query: String,
        files: List<ReviewSource>,
        revision: Int,
        chart: ChartType,
    ) {
        if (!actions.scope.isActive) return
        // The review context is captured here on the EDT; the client, which reads the password safe, starts on IO.
        val start =
            try {
                actions.search()
            } catch (e: Exception) {
                if (e is CancellationException || e is ControlFlowException) throw e
                LOG.warn("Could not start the Charts search", e)
                view.searchStatus = "The search could not start. See the IDE log."
                return refresh(chart)
            }
        view.searchRunning = true
        view.searchStatus = "Searching…"
        actions.scope.launchEntered {
            try {
                ensureActive()
                val paths = withContext(Dispatchers.IO) { start().find(query) }
                presentation.searchFinished(query, paths, files, revision, currentRevision())
            } catch (e: Exception) {
                if (e is CancellationException || e is ControlFlowException) throw e
                LOG.warn("Charts search failed", e)
                view.searchStatus = chartSearchFailure(e)
            } finally {
                view.searchRunning = false
                if (isActive && anyOpen()) refresh(chart)
            }
        }
    }
}

/**
 * A one-line query and Send: the model lists and reads the review's files and names the matching paths. The result
 * becomes a Search tab rather than filtering the current one.
 */
internal fun chartSearchRow(
    runner: ChartSearchRunner,
    view: ChartsViewState,
    diff: Boolean,
    files: List<ReviewSource>,
    revision: Int,
    chart: ChartType,
    clear: () -> Unit,
): JComponent {
    val status =
        object : JLabel(view.searchStatus.orEmpty()) {
            override fun getPreferredSize(): Dimension =
                super.getPreferredSize().apply {
                    width = minOf(width, chartsScaled(100))
                }
        }.apply {
            name = "charts-search-status"
            font = chartsFont(JBFont.small())
            foreground = UIUtil.getContextHelpForeground()
            toolTipText = view.searchStatus
            isVisible = text.isNotEmpty()
        }
    val field =
        JBTextField(view.searchQuery).apply {
            name = "charts-search-field"
            columns = 12
            emptyText.text = chartSearchHint(diff)
            accessibleContext.accessibleName = "Search query"
            isEnabled = !view.searchRunning
            document.addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) {
                        view.searchQuery = text
                    }
                },
            )
        }
    val send =
        PillButton(
            if (view.searchRunning) "Searching…" else "Send",
            "charts-search-send",
            "Ask the model which files match; the matches open in a Search tab",
            primary = true,
        ).apply {
            font = chartsFont(JBFont.small())
            isEnabled = !view.searchRunning
        }
    val start = {
        val query = field.text.trim()
        if (query.isNotEmpty() && !view.searchRunning) {
            runner.run(query, files, revision, chart)
            field.isEnabled = false
            send.isEnabled = false
            send.text = "Searching…"
            status.text = view.searchStatus
            status.toolTipText = view.searchStatus
            status.isVisible = true
        }
    }
    field.addActionListener { start() }
    send.addActionListener { start() }
    return JPanel(BorderLayout(chartsScaled(6), 0)).apply {
        name = "charts-search"
        isOpaque = false
        add(field, BorderLayout.CENTER)
        add(
            JPanel(FlowLayout(FlowLayout.LEFT, chartsScaled(6), 0)).apply {
                isOpaque = false
                add(send)
                add(status)
                if (view.searchResult != null && !view.searchRunning) {
                    add(
                        InplaceButton(IconButton("Clear search", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) {
                            view.searchResult = null
                            view.searchStatus = null
                            clear()
                        }.apply {
                            name = "charts-search-clear"
                            cursor = Cursor.getDefaultCursor()
                        },
                    )
                }
            },
            BorderLayout.EAST,
        )
    }
}
