package dev.insight.diff

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffContext
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffExtension
import com.intellij.diff.DiffManager
import com.intellij.diff.EditorDiffViewer
import com.intellij.diff.FrameDiffTool
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.tools.util.base.DiffViewerListener
import com.intellij.diff.tools.util.side.OnesideTextDiffViewer
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.Side
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Pair
import com.intellij.openapi.util.UserDataHolder
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.ui.JBUI
import dev.insight.core.EmbeddedDiffPanel
import dev.insight.core.createEmbeddedDiffPanel
import dev.insight.model.ReviewFile
import dev.insight.model.sourceLineCount
import dev.insight.review.LineTrace
import dev.insight.review.ui.highlightLines
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

internal fun createFullFileSnapshot(file: ReviewFile): LightVirtualFile {
    val label = if (file.status == "deleted") file.beforeLabel else file.afterLabel
    val type = FileTypeManager.getInstance().getFileTypeByFileName(file.path.substringAfterLast('/'))
    return LightVirtualFile("${file.path.substringAfterLast('/')} ($label snapshot)", type, requireNotNull(file.fullFileText)).apply {
        isWritable = false
    }
}

/** Build each native diff only when visited, keeping large folders inexpensive to open. */
internal fun createDirectoryDiffChain(
    project: Project?,
    files: List<ReviewFile>,
    session: (() -> ReviewDiffSession?)? = null,
): SimpleDiffRequestChain {
    require(files.isNotEmpty())
    return SimpleDiffRequestChain.fromProducers(
        files.map { file ->
            object : DiffRequestProducer {
                override fun getName() = file.path

                override fun process(
                    context: UserDataHolder,
                    indicator: ProgressIndicator,
                ): SimpleDiffRequest {
                    indicator.checkCanceled()
                    return createDiffRequest(project, file, session)
                }
            }
        },
    )
}

internal fun showDirectoryDiff(
    project: Project,
    files: List<ReviewFile>,
    session: () -> ReviewDiffSession?,
) {
    if (files.isNotEmpty()) {
        DiffManager.getInstance().showDiff(
            project,
            createDirectoryDiffChain(project, files, session),
            DiffDialogHints.DEFAULT,
        )
    }
}

internal fun createDiffRequest(
    project: Project?,
    file: ReviewFile,
    session: (() -> ReviewDiffSession?)? = null,
): SimpleDiffRequest {
    val factory = DiffContentFactory.getInstance()
    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(file.path.substringAfterLast('/'))
    val request =
        if (file.before != null && file.after != null) {
            SimpleDiffRequest(
                file.path,
                factory.create(project, file.before, fileType),
                factory.create(project, file.after, fileType),
                "${file.previousPath ?: file.path} · ${file.beforeLabel}",
                "${file.path} · ${file.afterLabel}",
            )
        } else {
            SimpleDiffRequest(
                file.path,
                factory.create(project, ""),
                factory.create(project, file.patch),
                "Before",
                if (file.textOmitted) "Patch only: the change is too large to keep full files" else "Content unavailable",
            )
        }
    request.putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true)
    request.putUserData(REVIEW_DIFF_FILE, file)
    request.putUserData(REVIEW_DIFF_SESSION, session)
    return request
}

/**
 * Opens [file]'s diff scrolled to the first of [lines] and highlights them on their side. [ReviewDiffHighlighter] adds the
 * highlights when the IDE creates the viewer; a unified viewer has no editor per side and only scrolls.
 */
internal fun showDiffLines(
    project: Project,
    file: ReviewFile,
    lines: LineTrace,
    session: (() -> ReviewDiffSession?)? = null,
) {
    val request = createDiffRequest(project, file, session)
    val (side, first) = lines.after.minOrNull()?.let { Side.RIGHT to it } ?: lines.before.minOrNull()?.let { Side.LEFT to it } ?: return
    request.putUserData(DiffUserDataKeys.SCROLL_TO_LINE, Pair.create(side, first - 1))
    request.putUserData(REVIEW_DIFF_HIGHLIGHTS, listOf(lines.before, lines.after))
    DiffManager.getInstance().showDiff(project, request)
}

/** Highlights the [REVIEW_DIFF_HIGHLIGHTS] lines of each side in the editors of a newly created diff viewer. */
internal class ReviewDiffHighlighter : DiffExtension() {
    override fun onViewerCreated(
        viewer: FrameDiffTool.DiffViewer,
        context: DiffContext,
        request: DiffRequest,
    ) {
        val sides = request.getUserData(REVIEW_DIFF_HIGHLIGHTS) ?: return
        val project = context.project ?: return
        val editors = (viewer as? EditorDiffViewer)?.editors ?: return
        val documents = (request as? ContentDiffRequest)?.contents?.map { (it as? DocumentContent)?.document } ?: return
        editors.forEach { editor ->
            val index = documents.indexOf(editor.document)
            if (index in sides.indices) highlightLines(project, editor, sides[index])
        }
    }
}

/**
 * Embeds the IDE's native read-only diff viewer for a snapshot file inside a canvas card, optionally opened at the
 * zero-based line [scrollTo] of one side.
 */
internal class DiffFileEditor(
    val file: ReviewFile,
    project: Project?,
    scrollTo: Pair<Side, Int>? = null,
    session: (() -> ReviewDiffSession?)? = null,
) : JPanel(BorderLayout()),
    Disposable {
    private val request =
        createDiffRequest(
            project,
            file,
            session,
        ).apply { scrollTo?.let { putUserData(DiffUserDataKeys.SCROLL_TO_LINE, it) } }

    /** Estimates the preview height until the native viewer has computed its diff. */
    internal val estimatedPreviewLineCount: Int by lazy {
        maxOf(1, sourceLineCount(file.patch), request.contents.maxOf { (it as? DocumentContent)?.document?.lineCount ?: 0 })
    }
    internal val panel: EmbeddedDiffPanel = createEmbeddedDiffPanel(project, request)
    internal val editors: List<EditorEx>
        get() =
            EditorFactory
                .getInstance()
                .allEditors
                .filterIsInstance<EditorEx>()
                .filter { !it.isDisposed && SwingUtilities.isDescendingFrom(it.component, panel.component) }

    /** The editors showing one side; none when the viewer merges both sides into one document, as the unified viewer does. */
    internal fun editors(side: Side): List<EditorEx> {
        val document = (request.contents[side.index] as? DocumentContent)?.document ?: return emptyList()
        return editors.filter { it.document == document }
    }

    private val baseFontSize = editors.firstOrNull()?.colorsScheme?.editorFontSize ?: JBUI.Fonts.label().size
    private var zoom = 1.0
    internal var isDisposed = false
        private set

    /** The line still to scroll to: the viewer scrolls on creation, but that position is lost while it has no size. */
    private var pendingScroll: Pair<Side, Int>? = scrollTo
    private var observedViewer: DiffViewerBase? = null

    init {
        Disposer.register(this, panel)
        panel.addViewerChangedListener(this) {
            applyZoom()
            observeViewer()
        }
        add(panel.component, BorderLayout.CENTER)
        observeViewer()
        addComponentListener(
            object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = applyPendingScroll()
            },
        )
    }

    /** Scrolls to the zero-based [line] of [side], once the viewer is laid out and has computed its diff. */
    fun scrollTo(
        side: Side,
        line: Int,
    ) {
        pendingScroll = Pair.create(side, line)
        applyPendingScroll()
    }

    private fun observeViewer() {
        val viewer = panel.activeViewer as? DiffViewerBase ?: return
        if (viewer === observedViewer) return
        observedViewer = viewer
        viewer.addListener(
            object : DiffViewerListener() {
                override fun onAfterRediff() = applyPendingScroll()
            },
        )
        applyPendingScroll()
    }

    private fun applyPendingScroll() {
        val target = pendingScroll ?: return
        val viewer = panel.activeViewer as? DiffViewerBase ?: return
        if (isDisposed || viewer.isDisposed || viewer.hasPendingRediff()) return
        val shown = (viewer as? EditorDiffViewer)?.editors.orEmpty()
        if (shown.isEmpty() || shown.any { it.scrollingModel.visibleArea.height <= 0 }) return
        pendingScroll = null
        when (viewer) {
            is TwosideTextDiffViewer -> viewer.scrollToLine(target.first, target.second)
            is UnifiedDiffViewer -> viewer.scrollToLine(target.first, target.second)
            is OnesideTextDiffViewer -> if (editors(target.first).isNotEmpty()) viewer.scrollToLine(target.second)
        }
    }

    /** Scales only the viewer's text, for hosts that size the component themselves, such as the summary tree. */
    fun zoomText(zoom: Double) {
        if (this.zoom == zoom) return
        this.zoom = zoom
        applyZoom()
    }

    fun resizeFor(
        width: Int,
        zoom: Double,
    ) {
        this.zoom = zoom
        applyZoom()
        preferredSize = Dimension(width, heightFor(file, zoom, editors.firstOrNull { !it.isDisposed }?.lineHeight))
    }

    private fun applyZoom() {
        val fontSize = (baseFontSize * zoom).toFloat()
        editors.forEach { if (!it.isDisposed) it.setFontSize(fontSize) }
    }

    override fun dispose() {
        if (isDisposed) return
        isDisposed = true
        Disposer.dispose(panel)
    }

    companion object {
        /** The height [resizeFor] gives [file]'s viewer; without a [lineHeight] it estimates one, for placeholders. */
        internal fun heightFor(
            file: ReviewFile,
            zoom: Double,
            lineHeight: Int? = null,
        ): Int {
            val lineCount = maxOf(sourceLineCount(file.before), sourceLineCount(file.after), sourceLineCount(file.patch), 1)
            return ((lineHeight ?: (JBUI.scale(20) * zoom).roundToInt()) * lineCount + (JBUI.scale(64) * zoom).roundToInt()).coerceIn(
                (JBUI.scale(180) * zoom).roundToInt(),
                (JBUI.scale(420) * zoom).roundToInt(),
            )
        }
    }
}
