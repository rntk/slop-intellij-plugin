package dev.insight.review.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.core.LatestRun
import dev.insight.linkedtext.MAX_REPORT_CHARS
import dev.insight.linkedtext.ProjectReportFiles
import dev.insight.linkedtext.ProjectReportSnapshot
import dev.insight.linkedtext.ReportIndexedEntry
import dev.insight.linkedtext.ReportProjectIndex
import dev.insight.linkedtext.ReportThemeColors
import dev.insight.linkedtext.findReportSourceFileSuspending
import dev.insight.linkedtext.renderMarkdownReport
import dev.insight.linkedtext.renderPlainTextReport
import dev.insight.linkedtext.reportThemeColors
import dev.insight.links.ProjectSymbols
import dev.insight.links.SymbolNames
import dev.insight.model.ReviewSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LOG = logger<ReportLoader>()

/**
 * How many characters of a report file are read: enough that the text is still over [MAX_REPORT_CHARS] after CRLF line
 * endings become LF, so the rendered report shows its truncation notice, without loading a huge log whole.
 */
internal const val REPORT_READ_CHARS = MAX_REPORT_CHARS * 2 + 1

/** A report's text and the file it was read from, if any. */
internal class LoadedReport(
    val file: VirtualFile?,
    val text: String,
)

/** Where [ReportLoader] gets the project's files, its symbol names and the reports' text. */
internal interface ReportSourceAccess {
    /** Whether there is an open project to index; without one, links resolve against the review's own files. */
    val hasProject: Boolean

    suspend fun snapshot(
        reviewFiles: List<ReviewSource>,
        reportFileDir: String?,
        fresh: Boolean,
    ): ProjectReportSnapshot

    suspend fun symbolNames(): SymbolNames

    /** Reads [source], a project file by its [absolutePath] when known; throws with a message for the reader. */
    suspend fun read(
        source: ReportSource,
        absolutePath: String?,
    ): LoadedReport
}

/** Reads reports and their index from [project]. */
internal class ProjectReportSourceAccess(
    private val project: Project?,
) : ReportSourceAccess {
    override val hasProject: Boolean get() = project != null && !project.isDisposed

    override suspend fun snapshot(
        reviewFiles: List<ReviewSource>,
        reportFileDir: String?,
        fresh: Boolean,
    ): ProjectReportSnapshot = openProject().service<ProjectReportFiles>().snapshotFor(reviewFiles, reportFileDir, fresh = fresh)

    override suspend fun symbolNames(): SymbolNames = ProjectSymbols.names(openProject())

    override suspend fun read(
        source: ReportSource,
        absolutePath: String?,
    ): LoadedReport =
        when (source) {
            is ReportSource.PastedText -> LoadedReport(null, source.text)
            is ReportSource.ExternalFile -> readFile(source.file, source)
            is ReportSource.ProjectFile ->
                readFile(
                    findReportSourceFileSuspending(openProject(), source.path, absolutePath)
                        ?: error("Cannot find ${source.path} in the project"),
                    source,
                )
        }

    private suspend fun readFile(
        file: VirtualFile,
        source: ReportSource,
    ) = LoadedReport(file, readVirtualFileTextSuspending(file, REPORT_READ_CHARS) ?: error("Cannot read ${source.label}"))

    private fun openProject(): Project = project ?: error("No active project")
}

/**
 * Loads the report [view] names, indexes the project its links point into, and renders it, again whenever the index or the
 * symbol names it was rendered with are replaced. Only the current render can update the view. Runs on the single thread
 * [scope] dispatches to; [scope] is only asked for once there is work.
 */
internal class ReportLoader(
    private val view: ReportViewerState,
    private val sources: ReportSourceAccess,
    private val scope: () -> CoroutineScope,
    private val colors: () -> ReportThemeColors = ::reportThemeColors,
    /** The report could not be loaded and [ReportViewerState.errorMessage] says why; runs instead of [changed]. */
    private val failed: () -> Unit,
    /** What [view] shows changed. */
    private val changed: () -> Unit,
) {
    private var disposed = false
    private var snapshot: ProjectReportSnapshot? = null
    private var snapshotRevision: Int = -1
    private var snapshotDir: String? = null
    private var indexJob: Job? = null
    private val rendering = LatestRun()
    private var symbolNames: SymbolNames = SymbolNames.NONE
    private var symbolJob: Job? = null
    private var reloadOnShow = false

    /** The review data of the open page, null while it is closed. */
    var content: ReportViewerCard? = null
        private set

    /** The file the report was last read from; null for pasted text. */
    var file: VirtualFile? = null
        private set

    val index: ReportProjectIndex? get() = snapshot?.index

    /** The review changed under the open page: index its files again once they were indexed before. */
    fun contentChanged(content: ReportViewerCard) {
        this.content = content
        if (snapshot != null && snapshotRevision != content.revision) {
            ensureProjectIndex(content, forceReload = true, rerender = view.source != null)
        }
    }

    /**
     * The page closed: drop the rendered HTML, the file text and the project index, which can be large, and keep only the
     * source and scroll. [prepare] loads the report again when the page reopens. Pasted text stays, as it is the source.
     */
    fun release() {
        content = null
        if (view.rendered == null && !view.loading && snapshot == null && indexJob?.isActive != true) return
        rendering.abandon()
        indexJob?.cancel()
        view.rendered = null
        view.loading = false
        if (view.source !is ReportSource.PastedText) {
            view.rawContent = null
            view.rawContentSource = null
        }
        snapshot = null
        snapshotRevision = -1
        snapshotDir = null
        view.reportFiles = emptyList()
        view.indexLoaded = false
        if (view.source != null && view.errorMessage == null) reloadOnShow = true
    }

    /** The page is about to be built for [content]: index the project unless that is done, and load a released report again. */
    fun prepare(content: ReportViewerCard) {
        this.content = content
        val reload = reloadOnShow && view.source != null && view.rendered == null && !view.loading
        reloadOnShow = false
        if (snapshot == null || snapshotRevision != content.revision || snapshotDir != view.source?.reportFileDir) {
            ensureProjectIndex(content, forceReload = false, rerender = view.source != null && view.rendered == null)
        }
        // Pasted text re-renders once the index is ready; a file is read again. The page is not shown yet, so no refresh runs here.
        if (reload && view.rawContent == null) load()
    }

    /** Reloads the project index and the active report. */
    fun reload() {
        val content = content
        indexJob?.cancel()
        snapshot = null
        val src = view.source
        if (src != null && src !is ReportSource.PastedText) {
            view.rawContent = null
            view.rawContentSource = null
        }
        if (content != null) ensureProjectIndex(content, forceReload = true, rerender = false)
        if (src != null) load() else changed()
    }

    /** Renders the text already read again, as after a theme switch; nothing before the first rendering. */
    fun rerender() {
        if (disposed || view.rendered == null) return
        val text = view.rawContent
        if (text != null && view.rawContentSource === view.source) show(text)
    }

    /** Shows the report in the mode now chosen, from the text already read when there is any. */
    fun showAgain() {
        val text = view.rawContent
        if (text != null && view.rawContentSource === view.source) {
            show(text)
        } else if (view.source != null) {
            load()
        } else {
            changed()
        }
    }

    fun dispose() {
        disposed = true
        symbolJob?.cancel()
        indexJob?.cancel()
        rendering.abandon()
        content = null
    }

    private fun ensureProjectIndex(
        content: ReportViewerCard,
        forceReload: Boolean,
        rerender: Boolean,
    ) {
        if (disposed) return
        val reportDir = view.source?.reportFileDir
        if (!sources.hasProject) {
            val entries =
                content.reviewFiles.map {
                    ReportIndexedEntry(it.path, it.absolutePath.takeIf { abs -> abs.isNotBlank() }, inReviewScope = true)
                }
            snapshot = ProjectReportSnapshot(ReportProjectIndex(fileEntries = entries, reportFileDir = reportDir), emptyList())
            snapshotRevision = content.revision
            snapshotDir = reportDir
            view.indexLoaded = true
            val currentText = rerenderableText(view.source, view.rawContent, view.rawContentSource, rendering.isRunning)
            if (rerender && currentText != null) show(currentText)
            return
        }
        loadSymbolNames()
        if (!forceReload && indexJob?.isActive == true && snapshotRevision == content.revision && snapshotDir == reportDir) return
        indexJob?.cancel()
        val reviewFilesSnapshot = content.reviewFiles
        val revision = content.revision
        indexJob =
            scope().launch {
                try {
                    val loaded = sources.snapshot(reviewFilesSnapshot, reportDir, fresh = forceReload)
                    if (disposed || !sources.hasProject) return@launch
                    snapshot = loaded
                    snapshotRevision = revision
                    snapshotDir = reportDir
                    view.reportFiles = loaded.reportFiles
                    view.indexLoaded = true
                    val currentText = rerenderableText(view.source, view.rawContent, view.rawContentSource, rendering.isRunning)
                    if (currentText != null) {
                        show(currentText)
                    } else {
                        changed()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is ControlFlowException) throw e
                    LOG.warn("Could not index project report files", e)
                }
            }
    }

    /** Loads the project's declared names, which wait for indexing, and renders the report again once they link symbols. */
    private fun loadSymbolNames() {
        if (symbolJob?.isActive == true) return
        symbolJob =
            scope().launch {
                try {
                    val names = sources.symbolNames()
                    if (disposed || !sources.hasProject || names === symbolNames) return@launch
                    symbolNames = names
                    val currentText = rerenderableText(view.source, view.rawContent, view.rawContentSource, rendering.isRunning)
                    if (currentText != null) show(currentText)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is ControlFlowException) throw e
                    LOG.warn("Could not collect project symbol names", e)
                }
            }
    }

    /** Reads and renders the report [view] names, replacing one still loading. */
    fun load() {
        if (disposed) return
        val content = content
        val src = view.source ?: return
        val run = rendering.begin()
        view.loading = true
        view.errorMessage = null
        changed()

        if (!run.isCurrent) return
        run.launch(scope()) {
            try {
                ensureActive()
                val absolutePath = (src as? ReportSource.ProjectFile)?.let { it.absolutePath ?: index?.absolutePathFor(it.path) }
                val loaded = sources.read(src, absolutePath)
                ensureActive()
                if (!run.canPublish(src)) return@launch
                file = loaded.file
                view.rawContent = loaded.text
                view.rawContentSource = src
                renderLoadedText(run, src, loaded.text, this@ReportLoader.content ?: content)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is ControlFlowException) throw e
                ensureActive()
                if (!run.canPublish(src)) return@launch
                LOG.warn("Could not load report", e)
                fail(e.message ?: "Could not load report", dropText = true)
            }
        }
    }

    /** Renders [text] as the report [view] names, replacing one still loading. */
    fun show(text: String) {
        if (disposed) return
        val content = content
        val src = view.source ?: return
        val run = rendering.begin()
        view.loading = true
        view.errorMessage = null
        run.launch(scope()) {
            try {
                ensureActive()
                renderLoadedText(run, src, text, content)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is ControlFlowException) throw e
                ensureActive()
                if (!run.canPublish(src)) return@launch
                LOG.warn("Could not render report", e)
                // Keep the text for [showAgain] to render without reading it again.
                fail(e.message ?: "Could not render report", dropText = false)
            }
        }
    }

    private fun LatestRun.Run.canPublish(src: ReportSource): Boolean = isCurrent && view.source === src

    /** Ends the current render with [message]; [dropText] forgets the text read. */
    private fun fail(
        message: String,
        dropText: Boolean,
    ) {
        view.loading = false
        view.rendered = null
        if (dropText) {
            view.rawContent = null
            view.rawContentSource = null
        }
        view.errorMessage = message
        failed()
    }

    private suspend fun renderLoadedText(
        run: LatestRun.Run,
        src: ReportSource,
        text: String,
        content: ReportViewerCard?,
    ) {
        for (attempt in 0 until 2) {
            val effectiveContent = this.content ?: content
            val index = ensureIndexReady(run, src, effectiveContent)
            val usedSnapshot = snapshot
            val usedSymbols = symbolNames
            if (!run.canPublish(src)) return
            val rawMode = isRawReportMode(view.rawTextOverride, view.source, view.rawContent)
            val colors = colors()
            val rendered =
                withContext(Dispatchers.Default) {
                    if (rawMode) {
                        renderPlainTextReport(text, index, colors, mapSource = true, symbols = usedSymbols)
                    } else {
                        renderMarkdownReport(text, index, colors, mapSource = true, symbols = usedSymbols)
                    }
                }
            if (!run.canPublish(src)) return
            val latestSnapshot = snapshot
            if (attempt == 0 && latestSnapshot != null && latestSnapshot !== usedSnapshot && snapshotDir == src.reportFileDir) {
                continue
            }
            if (attempt == 0 && symbolNames !== usedSymbols) continue
            view.rendered = rendered
            view.loading = false
            view.errorMessage = null
            changed()
            return
        }
    }

    private suspend fun ensureIndexReady(
        run: LatestRun.Run,
        src: ReportSource,
        content: ReportViewerCard?,
    ): ReportProjectIndex {
        val reportFileDir = src.reportFileDir
        val reviewFiles = content?.reviewFiles.orEmpty()
        val rev = content?.revision ?: -1
        val existing = snapshot
        if (existing != null && snapshotRevision == rev && snapshotDir == reportFileDir) {
            return existing.index
        }
        if (!sources.hasProject) {
            val entries =
                reviewFiles.map {
                    ReportIndexedEntry(it.path, it.absolutePath.takeIf { abs -> abs.isNotBlank() }, inReviewScope = true)
                }
            return ReportProjectIndex(fileEntries = entries, reportFileDir = reportFileDir)
        }
        val loaded = sources.snapshot(reviewFiles, reportFileDir, fresh = false)
        currentCoroutineContext().ensureActive()
        if (run.canPublish(src)) {
            snapshot = loaded
            snapshotRevision = rev
            snapshotDir = reportFileDir
            view.reportFiles = loaded.reportFiles
            view.indexLoaded = true
        }
        return loaded.index
    }
}

/** [rawContent] when it was read from the report still shown and no rendering is under way; else null. */
internal fun rerenderableText(
    source: ReportSource?,
    rawContent: String?,
    contentSource: ReportSource?,
    rendering: Boolean,
): String? = rawContent?.takeIf { source != null && contentSource === source && !rendering }
