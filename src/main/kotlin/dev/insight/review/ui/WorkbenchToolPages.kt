package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBTabbedPane
import dev.insight.apilog.ApiLogPanel
import dev.insight.apilog.ApiLogs
import dev.insight.canvas.CanvasSessionsPanel
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.openReviewCanvas
import javax.swing.JComponent

/**
 * Pages that do not depend on a review tab's scope, opened in the editor area from the hub's Tools section instead of
 * from tool windows of their own: the saved canvas sessions and the API traffic logs. Each page is built on first open
 * and lives as long as the project; closing its editor only detaches it.
 */
@Service(Service.Level.PROJECT)
internal class WorkbenchToolPages(
    private val project: Project,
) : Disposable {
    private var disposed = false
    private val pages = mutableMapOf<String, ReviewCanvasFile>()

    /** Opens the project's saved canvas sessions. */
    fun openCanvasSessions(focus: Boolean = true) =
        open(CANVAS_SESSIONS_TITLE, focus) {
            CanvasSessionsPanel(project).also { Disposer.register(this, it) }
        }

    /** Opens the raw LLM and Decisions API traffic, one tab per service. */
    fun openApiLogs(focus: Boolean = true) =
        open(API_LOGS_TITLE, focus) {
            JBTabbedPane().apply {
                for ((title, log) in listOf("LLM" to { ApiLogs.llm }, "Decisions" to { ApiLogs.decisions })) {
                    addTab(title, ApiLogPanel(project, log).also { Disposer.register(this@WorkbenchToolPages, it) })
                }
            }
        }

    private fun open(
        title: String,
        focus: Boolean,
        create: () -> JComponent,
    ) {
        if (disposed || project.isDisposed) return
        val file =
            pages.getOrPut(title) {
                val component = create()
                ReviewCanvasFile(
                    object : ReviewCanvasOwner {
                        override val canvas: JComponent = component
                        override val isDisposed: Boolean get() = disposed
                        override val canvasTitle: String = title

                        override fun canvasSelected() = Unit
                    },
                )
            }
        openReviewCanvas(project, file, focus)
    }

    override fun dispose() {
        disposed = true
        val manager = if (project.isDisposed) null else FileEditorManager.getInstance(project)
        pages.values.forEach { file ->
            manager?.closeFile(file)
            file.setValid(false)
        }
        pages.clear()
    }

    companion object {
        const val CANVAS_SESSIONS_TITLE = "Canvas Sessions"
        const val API_LOGS_TITLE = "Insight API Logs"

        fun getInstance(project: Project): WorkbenchToolPages = project.service()
    }
}
