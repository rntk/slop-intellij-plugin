package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatTool
import dev.insight.agent.projectContextTools
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.llm.CompletionFn
import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.constructs.ConstructExportContext
import dev.insight.review.constructs.ConstructExportEntry
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructSiteSource
import dev.insight.review.constructs.FileConstructs
import dev.insight.review.constructs.constructSiteSources
import dev.insight.review.constructs.constructTopicGenerator
import dev.insight.review.constructs.constructTopicReason
import dev.insight.review.constructs.constructTopicReasons
import dev.insight.review.constructs.constructTopicsFor
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredPrompts
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JMenu
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingConstants

private val LOG = logger<ConstructTopicsTab>()
private const val RENDER_BATCH_MS = 250L

/**
 * The Topics tab of the Constructs page: each construct site in the current filter is classified by the model
 * into a hierarchical topic with the shared topic pipeline, and shown with the shared topics card. Topics are kept per
 * site while its file text is unchanged, so filters and rescans keep what was classified.
 */
internal class ConstructTopicsTab(
    private val project: Project?,
    private val openSite: (path: String, line: Int) -> Unit,
    private val revealSite: (path: String, range: ConstructRange) -> Unit,
    private val completion: suspend () -> CompletionFn? = { ChatSettings.getInstance().deferredCompletion() },
    private val tools: () -> List<ChatTool> = { project?.let(::projectContextTools).orEmpty() },
    private val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    private val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    private val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    private val summaryActions: ContextSummaryActions? = null,
    private val onChatOccurrence: ((FileConstructs, ConstructRange) -> Unit)? = null,
) : Disposable {
    val component = JPanel(BorderLayout())

    private val scope = lazy { uiCoroutineScope(project) }
    private var disposed = false
    private val reviewed = ReviewedFiles()
    private var job: Job? = null
    private var run = 0
    private var status: String? = null

    /** Every site of the scanned report, built when first shown, and its topics; both follow rescans. */
    private var sitesFor: ConstructReport? = null
    private var allSites: List<ConstructSiteSource> = emptyList()
    private var sitesByPath: Map<String, ConstructSiteSource> = emptyMap()
    private var sourcesByPath: Map<String, ReviewSource> = emptyMap()
    private var topics: ReviewTopics? = null
    private val reasons = HashMap<String, String>()

    /** The sites the page's filters leave, which a run classifies and the card shows. */
    private var shown: List<ConstructSiteSource> = emptyList()
    private var shownFor: Pair<List<ConstructSiteSource>, ConstructReport?>? = null
    private var card: TopicsCard? = null
    private var renderQueued = false

    private val topicsCard: TopicsCanvasCard =
        TopicsCanvasCard(
            ReviewVocabulary.CODE,
            reviewed,
            sourceActions = SourceCanvasActions(showDiffCard = ::reveal),
            summaryActions = SummaryCanvasActions(),
            topicActions = TopicCanvasActions(generateTopics = ::classifyOrStop, removeTopics = ::removeTopics),
            canvasActions =
                TopicsCanvasActions(
                    openFile = ::open,
                    openNode = { open(it.path) },
                    showNode = { reveal(it.path) },
                    openLines = { node, _ -> open(node.path) },
                    toggleReviewed = { node, value ->
                        reviewed.set(node.files, value)
                        topicsSyncReview()
                    },
                    refresh = ::render,
                ),
            project = project,
            labels =
                TopicsCardLabels(
                    "Construct topics",
                    "Construct sites grouped by their role and what they act on",
                    closeText = "Remove construct topics",
                    entry = "site",
                    entries = "sites",
                ),
            stickHeadersToBodyViewport = true,
        )

    private fun topicsSyncReview() {
        topicsCard.syncReview()
    }

    /** Shows the sites of [filtered], a view of [report], whose file texts come from [files]. */
    fun update(
        report: ConstructReport?,
        filtered: ConstructReport?,
        files: List<ReviewSource>,
    ) {
        if (report == null) {
            if (sitesFor != null) {
                sitesFor = null
                allSites = emptyList()
                sitesByPath = emptyMap()
                sourcesByPath = emptyMap()
            }
        } else {
            sourcesByPath = files.associateBy { it.path }
            if (report != sitesFor) {
                sitesFor = report
                allSites = constructSiteSources(report, sourcesByPath)
                sitesByPath = allSites.associateBy { it.path }
                topics = constructTopicsFor(allSites, topics)
                reasons.keys.retainAll(topics!!.labels.keys)
                reviewed.restore(allSites)
            }
        }
        val key = allSites to filtered
        if (shownFor != key) {
            shownFor = key
            shown =
                if (filtered == null) {
                    emptyList()
                } else {
                    val kept = filtered.files.flatMapTo(HashSet()) { file -> file.ranges.map { file.path to it } }
                    allSites.filter { (it.file.path to it.range) in kept }
                }
            card = null
        }
        render()
    }

    /** The topics of the shown sites, from the labels of every site. */
    private fun content(): TopicsCard? {
        val all = topics ?: return null
        val running = job?.isActive == true
        card?.takeIf { it.canRun == !running }?.let { return it }
        val paths = shown.mapTo(HashSet()) { it.path }
        val view = ReviewTopics(shown, all.labels.filterKeys { it in paths })
        return TopicsCard(view, constructTopicReasons(shown, reasons.filterKeys { it in paths }), canRun = !running).also { card = it }
    }

    private fun render() = keepFocusWithin(component) { renderTopics() }

    private fun renderTopics() {
        val content = content()
        topicsCard.update(content)
        component.removeAll()
        if (content == null || sitesFor == null) {
            component.add(
                JBLabel("Topics appear once the scan finishes.", SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
        } else {
            component.add(
                topicsCard.card(
                    content,
                    job?.isActive == true,
                    status,
                    entryMenu = entryMenu(content),
                ),
                BorderLayout.CENTER,
            )
            if (job?.isActive != true && status != null) {
                component.add(
                    JBLabel(status!!).apply {
                        name = "construct-topics-status"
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
                val sites = node.files.mapNotNull(sitesByPath::get)
                addConstructTopicContextItem(
                    this,
                    ownerProject,
                    node.label,
                    sites,
                    sourcesByPath,
                    openOnCanvas,
                    openOnWall,
                    reviewDestinations(),
                    summaryActions,
                )
                val single = sites.singleOrNull()
                if (single != null && onChatOccurrence != null) {
                    add(
                        javax.swing.JMenuItem("Chat about occurrence", AllIcons.Toolwindows.ToolWindowMessages).apply {
                            addActionListener { onChatOccurrence.invoke(single.file, single.range) }
                        },
                    )
                }
                if (sites.isNotEmpty()) {
                    add(
                        JMenu("Export").apply {
                            icon = AllIcons.ToolbarDecorator.Export
                            name = "construct-topics-export"
                            val isDiff = sourcesByPath.values.any { it is PatchSource }
                            populateConstructExportMenu(
                                menu = this,
                                project = ownerProject,
                                scope = { scope.value },
                                isDisposed = { disposed },
                                entriesProvider = {
                                    sites.map { ConstructExportEntry(it.file, it.range) } to
                                        ConstructExportContext(
                                            isDiff = isDiff,
                                            topicLabel = node.label,
                                        )
                                },
                            )
                        },
                    )
                }
            }
        }
    }

    private fun open(path: String) {
        val site = sitesByPath[path] ?: return
        openSite(site.file.path, site.range.startLine)
    }

    private fun reveal(path: String) {
        val site = sitesByPath[path] ?: return
        revealSite(site.file.path, site.range)
    }

    private fun removeTopics() {
        stop()
        topics = ReviewTopics(allSites)
        reasons.clear()
        status = null
        card = null
        render()
    }

    /** Coalesces a run's saved topics into one render per [RENDER_BATCH_MS]; the run's end renders once more. */
    private fun scheduleRender() {
        card = null
        if (renderQueued) return
        renderQueued = true
        scope.value.launch(Dispatchers.EDT) {
            try {
                delay(RENDER_BATCH_MS)
            } finally {
                renderQueued = false
            }
            if (disposed) return@launch
            card = null
            render()
        }
    }

    private fun stop() {
        run++
        job?.cancel()
        job = null
    }

    internal fun isRunning(): Boolean = job?.isActive == true

    /** Classifies every shown site without a topic, or all shown sites again once each has one; stops a running pass. */
    internal fun classifyOrStop() {
        if (job?.isActive == true) {
            stop()
            status = "Stopped. Classify again to continue."
            card = null
            render()
            return
        }
        val all = topics ?: return
        val sites = shown
        if (sites.isEmpty()) return
        val paths = sites.mapTo(HashSet()) { it.path }
        val again = sites.all { it.path in all.labels }
        val start = ReviewTopics(sites, if (again) emptyMap() else all.labels.filterKeys { it in paths })
        if (again) {
            topics = ReviewTopics(all.files, all.labels.filterKeys { it !in paths })
            reasons.keys.removeAll(paths)
        }
        val current = ++run

        fun current() = current == run
        status = "Classifying ${sites.size - start.labels.size} sites…"
        card = null
        job =
            scope.value.launch {
                var running = start

                suspend fun classify(progress: RawProgressReporter?) {
                    val complete = completion()
                    if (complete == null) {
                        status = "No model is configured. Set one up in Insight Chat settings."
                        return
                    }
                    val generator = constructTopicGenerator(complete, tools(), configuredPrompts())
                    val result =
                        withContext(Dispatchers.Default) {
                            generator.run(
                                running,
                                focus = "",
                                save = { path, topic ->
                                    withContext(Dispatchers.EDT) {
                                        running = running.assign(path, topic)
                                        if (current()) {
                                            // A rescan may have dropped the site; its topic then has nowhere to go.
                                            topics = topics?.let { known -> runCatching { known.assign(path, topic) }.getOrDefault(known) }
                                            scheduleRender()
                                        }
                                        running
                                    }
                                },
                                onProgress = { done, total ->
                                    withContext(Dispatchers.EDT) {
                                        progress?.fraction(if (total == 0) 1.0 else done.toDouble() / total)
                                        progress?.text("$done of $total sites classified")
                                        if (current()) status = "Classifying… $done of $total sites"
                                    }
                                },
                                onAnswer = { path, answer ->
                                    withContext(Dispatchers.EDT) { if (current()) constructTopicReason(answer)?.let { reasons[path] = it } }
                                },
                            )
                        }
                    if (current()) {
                        status = "${result.topics.labels.size} of ${result.topics.files.size} sites classified · " +
                            "${result.requests} requests" + (result.error?.let { " · Last failure: ${it.take(300)}" } ?: "")
                    }
                }
                try {
                    if (project == null) {
                        classify(null)
                    } else {
                        withBackgroundProgress(project, "Classifying construct sites", cancellable = true) {
                            reportRawProgress { classify(it) }
                        }
                    }
                } catch (e: CancellationException) {
                    if (current()) status = "Stopped. Classify again to continue."
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Error topic classification failed", e)
                    if (current()) status = "Classification failed: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    if (current()) {
                        job = null
                        card = null
                        render()
                    }
                }
            }
        render()
    }

    override fun dispose() {
        disposed = true
        stop()
        if (scope.isInitialized()) scope.value.cancel()
        topicsCard.dispose()
    }
}
