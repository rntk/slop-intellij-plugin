package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.settings.ChatSettings
import java.awt.Cursor
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * The Tools section of the review pages: tiles of the pages that do not depend on a review's source, the Report viewer, the
 * saved canvas sessions and the API logs. The Start page and each hub show one.
 */
internal class ReviewToolsSection(
    project: Project,
    parent: Disposable,
    /** Opens the Report viewer on a review canvas, so its links can reach the review's files. */
    openReportViewer: () -> Unit,
) {
    private val settings = ChatSettings.getInstance()

    internal val apiLogsRecordCheckBox =
        JBCheckBox(InsightBundle.message("review.hub.apilog.record"), settings.recordApiTraffic).apply {
            name = "review-hub-api-logs-record"
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
            toolTipText = InsightBundle.message("settings.apilog.record.comment")
            addActionListener { settings.recordApiTraffic = isSelected }
        }

    init {
        settings.onRecordApiTrafficChanged(parent) { enabled ->
            val sync = { if (apiLogsRecordCheckBox.isSelected != enabled) apiLogsRecordCheckBox.isSelected = enabled }
            if (SwingUtilities.isEventDispatchThread()) sync() else SwingUtilities.invokeLater(sync)
        }
    }

    /** The tool tiles; internal for tests. */
    internal val grid =
        ReviewTileGrid(
            listOf(
                ReviewTile(
                    REPORT_VIEWER_TOOL,
                    "Report viewer",
                    "Read Markdown or text files and agent reports with smart clickable project paths, line links, and context picker support",
                    open = openReportViewer,
                ),
                ReviewTile(
                    CANVAS_SESSIONS_TOOL,
                    "Canvas sessions",
                    "Browse, search, and reopen the saved canvas sessions of this project",
                ) { WorkbenchToolPages.getInstance(project).openCanvasSessions() },
                ReviewTile(
                    API_LOGS_TOOL,
                    "API logs",
                    "Inspect the raw request and response traffic of the LLM and Decisions APIs",
                    footer = apiLogsRecordCheckBox,
                ) { WorkbenchToolPages.getInstance(project).openApiLogs() },
            ),
        )

    val component: JComponent =
        JPanel(VerticalLayout(JBUI.scale(6))).apply {
            name = "review-hub-tools"
            border = JBUI.Borders.emptyTop(16)
            add(JLabel("Tools").apply { font = JBFont.label().asBold().biggerOn(2f) })
            add(
                JLabel("Not tied to the review's source").apply {
                    font = JBFont.label()
                    foreground = UIUtil.getContextHelpForeground()
                },
            )
            add(grid)
        }
}

/** The ids of the Tools tiles. */
internal const val REPORT_VIEWER_TOOL = "tool-report-viewer"
internal const val CANVAS_SESSIONS_TOOL = "tool-canvas-sessions"
internal const val API_LOGS_TOOL = "tool-api-logs"
