package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBTabbedPane
import dev.insight.apilog.ApiLogPanel
import dev.insight.apilog.ApiLogs
import dev.insight.canvas.CanvasSessionsPanel
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.openReviewCanvas
import javax.swing.JComponent

/**
 * Pages that do not depend on a review's scope, opened in the editor area from the hub's Tools section instead of
 * from tool windows of their own: the saved canvas sessions and the API traffic logs. Each page is built when opened
 * and disposed once its last editor closes, so a closed page neither keeps its components nor listens for updates.
 */
@Service(Service.Level.PROJECT)
internal class WorkbenchToolPages(
    private val project: Project,
) : Disposable {
    private var disposed = false
    private val pages = mutableMapOf<String, Page>()

    private class Page(
        val file: ReviewCanvasFile,
        val disposable: Disposable,
    )

    init {
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileClosed(
                    source: FileEditorManager,
                    file: VirtualFile,
                ) {
                    if (file !is ReviewCanvasFile || pages.values.none { it.file === file }) return
                    // Moving a tab to another window closes it before reopening it; release only a page that stays closed.
                    ApplicationManager.getApplication().invokeLater({ if (!source.isFileOpen(file)) release(file) }, project.disposed)
                }
            },
        )
    }

    /** Opens the project's saved canvas sessions. */
    fun openCanvasSessions(focus: Boolean = true) =
        open(CANVAS_SESSIONS_TITLE, focus) { parent ->
            CanvasSessionsPanel(project).also { Disposer.register(parent, it) }
        }

    /** Opens the raw LLM and Decisions API traffic, one tab per service. */
    fun openApiLogs(focus: Boolean = true) =
        open(API_LOGS_TITLE, focus) { parent ->
            JBTabbedPane().apply {
                for ((title, log) in listOf("LLM" to { ApiLogs.llm }, "Decisions" to { ApiLogs.decisions })) {
                    addTab(title, ApiLogPanel(project, log).also { Disposer.register(parent, it) })
                }
            }
        }

    private fun open(
        title: String,
        focus: Boolean,
        create: (parent: Disposable) -> JComponent,
    ) {
        if (disposed || project.isDisposed) return
        val page =
            pages.getOrPut(title) {
                val disposable = Disposer.newCheckedDisposable(this, title)
                val component = create(disposable)
                Page(
                    ReviewCanvasFile(
                        object : ReviewCanvasOwner {
                            override val canvas: JComponent = component
                            override val isDisposed: Boolean get() = disposed || disposable.isDisposed
                            override val canvasTitle: String = title

                            override fun canvasSelected() = Unit
                        },
                    ),
                    disposable,
                )
            }
        openReviewCanvas(project, page.file, focus)
    }

    /** Disposes a page whose last editor closed; opening it again builds a new one. */
    private fun release(file: VirtualFile) {
        val (title, page) = pages.entries.firstOrNull { it.value.file === file } ?: return
        pages.remove(title)
        page.file.setValid(false)
        Disposer.dispose(page.disposable)
    }

    override fun dispose() {
        disposed = true
        val manager = if (project.isDisposed) null else FileEditorManager.getInstance(project)
        pages.values.forEach { page ->
            manager?.closeFile(page.file)
            page.file.setValid(false)
        }
        pages.clear()
    }

    companion object {
        const val CANVAS_SESSIONS_TITLE = "Canvas Sessions"
        const val API_LOGS_TITLE = "Insight API Logs"

        fun getInstance(project: Project): WorkbenchToolPages = project.service()
    }
}
