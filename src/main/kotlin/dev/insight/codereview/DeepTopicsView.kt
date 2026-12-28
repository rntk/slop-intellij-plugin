package dev.insight.codereview

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatTool
import dev.insight.agent.findSourceFile
import dev.insight.agent.projectContextTools
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewCacheSession
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.ui.CameraKeys
import dev.insight.review.ui.CameraMemory
import dev.insight.review.ui.DocumentCameraHost
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.SourceCanvasActions
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.TopicCanvasActions
import dev.insight.review.ui.TopicsCanvasActions
import dev.insight.review.ui.TopicsCanvasCard
import dev.insight.review.ui.TopicsCard
import dev.insight.review.ui.TopicsCardLabels
import dev.insight.review.ui.addDeepTopicContextItem
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredContextChars
import dev.insight.settings.configuredPrompts
import dev.insight.ui.firstFocus
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingConstants

/**
 * The selected model's completion with its client created now, on IO: a missing or invalid model fails here, once, rather
 * than in every symbol's retried request.
 */
internal suspend fun configuredCompletion(): CompletionFn {
    val client = withContext(Dispatchers.IO) { ChatSettings.getInstance().createClient() }
    return client::complete
}

/** Extracts atoms from the PSI of [project], and shows its topics in the open editors. */
private class ProjectDeepTopicsHost(
    private val project: Project,
) : DeepTopicsHost {
    private val index = DeepTopicsIndex.getInstance(project)

    override suspend fun extract(
        files: List<CodeFile>,
        targetLines: IntRange?,
        targetName: String?,
    ): DeepTopicExtraction = extractDeepTopicUnits(project, files, targetLines, targetName)

    override suspend fun withProgress(
        title: String,
        work: suspend (report: (fraction: Double, text: String) -> Unit) -> Unit,
    ) = withBackgroundProgress(project, title, cancellable = true) {
        reportRawProgress { reporter ->
            work { fraction, text ->
                reporter.fraction(fraction)
                reporter.text(text)
            }
        }
    }

    override fun refreshEditors(paths: Set<String>) = index.requestEditorRefresh(paths)
}

/**
 * Reusable Swing view for Deep topics: decomposes [CodeFile]s into PSI symbol atoms ([DeepTopicSource]),
 * classifies them with [deepTopicGenerator], and renders them via [TopicsCanvasCard]. [DeepTopicsController] holds the
 * atoms, their topics and the runs.
 * Used both as a page in Code Review and inside the standalone [DeepTopicsEditor].
 */
internal class DeepTopicsView(
    private val project: Project?,
    /** Opens a symbol; [absolutePath] tells apart files with the same relative path under different content roots. */
    private val openAt: (path: String, absolutePath: String, line: Int) -> Unit = { path, absolutePath, line ->
        if (project != null) {
            findSourceFile(
                project,
                path,
                absolutePath,
            )?.let { OpenFileDescriptor(project, it, (line - 1).coerceAtLeast(0), 0).navigate(true) }
        }
    },
    /** Resolved once before a run; throws, or returns null, when no model is usable, so no symbol is attempted. */
    completion: suspend () -> CompletionFn? = { configuredCompletion() },
    tools: () -> List<ChatTool> = { project?.let(::projectContextTools).orEmpty() },
    private val onClose: (CanvasTabKey.DeepTopicsPage) -> Unit = {},
    private val onChanged: () -> Unit = {},
    private val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    private val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    private val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    private val summaryActions: ContextSummaryActions? = null,
    index: DeepTopicsIndexCore? = project?.let { DeepTopicsIndex.getInstance(it).core },
    /** Input characters a topic summary request may use. */
    summaryContextChars: () -> Int = { configuredContextChars() },
    /** Saved topic summaries by the content of each topic, reused across scopes and sessions; null keeps them in memory. */
    summaryCache: ReviewCacheSession? =
        project?.let { ReviewCacheSession(ReviewDiskCache.forProject(it), DEEP_TOPIC_SUMMARY_CACHE_MODE) },
) : Disposable {
    /** Marker panel so [dev.insight.review.ui.NoteCanvas] fills the viewport and skips outer card borders. */
    class Card : JPanel(BorderLayout()) {
        init {
            firstFocus { this }
        }
    }

    val component: Card get() = presentation(null).component

    private val scope = lazy { uiCoroutineScope(project) }
    private val reviewed = ReviewedFiles()

    private val controller =
        DeepTopicsController(
            project?.let(::ProjectDeepTopicsHost),
            scope::value,
            Dispatchers.EDT,
            completion,
            tools,
            index,
            summaryContextChars,
            ::configuredPrompts,
            summaryCache,
            object : DeepTopicsDisplay {
                override fun unitsReplaced(units: List<DeepTopicSource>) {
                    reviewed.restore(units)
                    presentations.values.forEach { it.cameraMemory.clear() }
                }

                override fun render() = this@DeepTopicsView.render()

                override fun topicsChanged() = onChanged()
            },
        )

    private val unsubscribeIndexClear: (() -> Unit)? =
        if (project != null && index === DeepTopicsIndex.getInstance(project).core) {
            DeepTopicsIndex.getInstance(project).addClearListener(controller::onIndexCleared)
        } else {
            null
        }

    private val presentations = mutableMapOf<CanvasTabKey.DeepTopicsPage?, Presentation>()

    private fun presentation(page: CanvasTabKey.DeepTopicsPage?): Presentation =
        presentations.getOrPut(page) { Presentation(page).also { render(it, controller.content()) } }

    fun component(page: CanvasTabKey.DeepTopicsPage): Card = presentation(page).component

    fun retainPages(pages: Set<CanvasTabKey.DeepTopicsPage>) {
        val iterator = presentations.iterator()
        while (iterator.hasNext()) {
            val (key, presentation) = iterator.next()
            if (key == null || key in pages) continue
            iterator.remove()
            presentation.dispose()
        }
        if (pages.isEmpty()) {
            stop()
            // No page shows the units any more: release them instead of keeping ~2x the scope's text for the review's lifetime.
            if (presentations.isEmpty()) controller.clearUnits()
        }
    }

    private inner class Presentation(
        page: CanvasTabKey.DeepTopicsPage?,
    ) {
        val component = Card()
        val cameraMemory = CameraMemory()
        val cameraKeys = CameraKeys(component)
        val topicsCard: TopicsCanvasCard =
            TopicsCanvasCard(
                ReviewVocabulary.CODE,
                reviewed,
                sourceActions = SourceCanvasActions(showDiffCard = { path -> open(path) }),
                summaryActions = SummaryCanvasActions(),
                topicActions =
                    TopicCanvasActions(
                        generateTopics = controller::classifyOrStop,
                        fillTopicSummaries = controller::summarizeOrStop,
                        topicSummariesRunning = controller::isSummarizing,
                        removeTopics = { if (page == null) controller.clearTopics() else onClose(page) },
                    ),
                canvasActions =
                    TopicsCanvasActions(
                        openFile = ::open,
                        openNode = { open(it.path) },
                        showNode = { open(it.path) },
                        openLines = { node, _ -> open(node.path) },
                        toggleReviewed = { node, value ->
                            reviewed.set(node.files, value)
                            presentations.values.forEach { it.topicsCard.syncReview() }
                        },
                        refresh = { render(this, controller.content()) },
                    ),
                project = project,
                labels =
                    TopicsCardLabels(
                        title = "Deep topics",
                        tooltip = "Functions, methods, and types grouped by responsibility using PSI",
                        closeText = if (page == null) "Clear deep topics" else "Close ${page.mode.label}",
                        entry = "symbol",
                        entries = "symbols",
                        fillSummaries = true,
                    ),
                stickHeadersToBodyViewport = true,
                fixedMode = page?.mode,
            )

        fun dispose() {
            cameraKeys.dispose()
            topicsCard.dispose()
            component.removeAll()
        }
    }

    fun setLoading(message: String) = controller.setLoading(message)

    fun setError(message: String) = controller.setError(message)

    /** Stops every run, for when the page is removed but the view is kept; see [DeepTopicsController.stop]. */
    fun stop() = controller.stop()

    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
        /** False for sources that are not the current checkout, so classifying them never rewrites the project's index. */
        liveIndex: Boolean = true,
    ) = controller.updateFiles(files, scopeLabel, targetLines, targetName, liveIndex)

    internal fun stats(): List<ReviewTileStat> = deepTopicStats(controller.state.topics)

    private fun render() {
        val content = controller.content()
        presentations.values.forEach { render(it, content) }
    }

    private fun render(
        presentation: Presentation,
        content: TopicsCard?,
    ) = keepFocusWithin(presentation.component) { renderTopics(presentation, content) }

    private fun renderTopics(
        presentation: Presentation,
        content: TopicsCard?,
    ) {
        val component = presentation.component
        val cameraKeys = presentation.cameraKeys
        presentation.topicsCard.update(content)
        component.removeAll()
        cameraKeys.target = null
        if (content == null) {
            val text = controller.placeholder ?: "Deep topics appear once symbols are loaded."
            component.add(
                JBLabel(text, SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
        } else {
            val running = controller.isClassifying
            val status = controller.status
            component.add(
                presentation.topicsCard.card(
                    content,
                    generationRunning = running,
                    status = controller.statusLine,
                    entryMenu = entryMenu(content),
                    camera =
                        DocumentCameraHost(presentation.cameraMemory, ownsKeys = true) { panel ->
                            cameraKeys.target = panel
                        },
                ),
                BorderLayout.CENTER,
            )
            if (!running && status != null) {
                component.add(
                    JBLabel(status).apply {
                        name = "deep-topics-status"
                        foreground = UIUtil.getContextHelpForeground()
                        border = JBUI.Borders.empty(4, 10)
                        setAllowAutoWrapping(true)
                        setCopyable(true)
                    },
                    BorderLayout.SOUTH,
                )
            }
        }
        component.revalidate()
        component.repaint()
    }

    private fun entryMenu(content: TopicsCard): ((String) -> JPopupMenu)? {
        val ownerProject = project ?: return null
        val nodes by lazy {
            content.reading.tree.nodes
                .associateBy { it.identity }
        }
        return { identity ->
            JPopupMenu().apply {
                val node = nodes[identity] ?: return@apply
                val units = node.files.mapNotNull(controller.state.units.byPath::get)
                addDeepTopicContextItem(
                    this,
                    ownerProject,
                    node.label,
                    units,
                    controller.state.sourcesByPath,
                    openOnCanvas,
                    openOnWall,
                    reviewDestinations(),
                    summaryActions,
                )
            }
        }
    }

    private fun open(path: String) {
        val unit = controller.state.units.byPath[path] ?: return
        openAt(unit.filePath, unit.absolutePath, unit.lines.first)
    }

    internal fun isRunning(): Boolean = controller.isClassifying

    internal fun isSummarizing(): Boolean = controller.isSummarizing

    internal fun summarizeOrStop() = controller.summarizeOrStop()

    internal fun classifyOrStop() = controller.classifyOrStop()

    override fun dispose() {
        unsubscribeIndexClear?.invoke()
        controller.dispose()
        if (scope.isInitialized()) scope.value.cancel()
        presentations.values.forEach { it.dispose() }
        presentations.clear()
    }
}
