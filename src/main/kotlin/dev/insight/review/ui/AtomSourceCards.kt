package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.atoms.AtomUnit
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.LayoutManager
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.border.MatteBorder

private const val CARD_PADDING = 4
private const val FOCUS_STRIPE_WIDTH = 2
private const val WIDTH_ALLOWANCE = 2
private const val SCROLLBAR_ALLOWANCE = 14
private const val CONTENT_GAP = 4
private const val ACTION_GAP = 8

/** Width reserved around the source or summary content. */
private fun chromeWidth(scale: Double): Int =
    zoomScaled(DocumentColumnsPanel.NOTE_INSET + CARD_PADDING + FOCUS_STRIPE_WIDTH, scale) + JBUI.scale(WIDTH_ALLOWANCE)

private fun scrollableChromeWidth(scale: Double): Int = chromeWidth(scale) + JBUI.scale(SCROLLBAR_ALLOWANCE)

/** How the reader resizes an Atoms source card: by dragging its outer edge, or double-clicking it to size it to its content again. */
internal class AtomCardResize(
    val drag: (dx: Int, done: Boolean) -> Unit,
    val reset: () -> Unit,
)

/** Which tab of an Atoms preview card is shown when summaries are available alongside source or diff. */
internal enum class AtomPreviewTab { SOURCE, SUMMARY }

/** An optional summary body and the label for the source or diff tab it is paired with. */
internal class SummaryTab(
    val body: JComponent,
    val sourceLabel: String,
    val onWidth: (Int) -> Unit,
)

/**
 * An Atoms source card: a header, optional conditional tabs (`Diff`/`Source` and `Summary`), then its body. It is as tall
 * as its active content up to [maxHeight], and scrolls beyond that; [wantedWidth] is how wide it would like to be on
 * screen, which its host may grant.
 */
internal class AtomSourceCard(
    private val header: JComponent,
    private val body: JComponent,
    /** The body's own height without scrolling, when it is a native viewer that scrolls itself; null for a scrolled body. */
    private val naturalBodyHeight: (() -> Int)?,
    private val sourceWantedWidth: () -> Int,
    private val maxHeight: () -> Int,
    private val minHeight: Int,
    resize: AtomCardResize?,
    private val scale: Double,
    private val summaryTab: SummaryTab? = null,
    initialTab: AtomPreviewTab = AtomPreviewTab.SOURCE,
    private val onTabChanged: ((AtomPreviewTab) -> Unit)? = null,
) : JPanel(BorderLayout()) {
    /** The scroll pane around a painted source body; null for a native viewer. */
    val scroll: JBScrollPane?
    private val summaryScroll: JBScrollPane?
    private val north: JComponent
    private val deck: TabDeckPanel?
    private var activeTabState: AtomPreviewTab = if (summaryTab != null) initialTab else AtomPreviewTab.SOURCE
    private var lastNotifiedWidth = -1

    /** The active tab on this card; always [AtomPreviewTab.SOURCE] when no summary tab is present. */
    val activeTab: AtomPreviewTab get() = activeTabState

    /** How wide the card would like to be on screen for its active tab; 0 on Summary keeps prose at column width. */
    val wantedWidth: Int get() = if (activeTabState == AtomPreviewTab.SUMMARY) 0 else sourceWantedWidth()

    init {
        background = UIUtil.getListBackground()
        val inner =
            pixelBorder(
                zoomScaled(CARD_PADDING, scale),
                (zoomScaled(DocumentColumnsPanel.NOTE_INSET, scale) - if (resize != null) JBUI.scale(GRIP_WIDTH) else 0).coerceAtLeast(0),
                zoomScaled(CARD_PADDING, scale),
                zoomScaled(CARD_PADDING, scale),
            )
        border =
            if (resize == null) {
                JBUI.Borders.compound(
                    MatteBorder(0, zoomScaled(FOCUS_STRIPE_WIDTH, scale), 0, 0, JBUI.CurrentTheme.Focus.focusColor()),
                    inner,
                )
            } else {
                inner
            }
        scroll =
            if (naturalBodyHeight == null) {
                JBScrollPane(body).apply {
                    border = null
                    isOpaque = false
                    viewport.isOpaque = false
                    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
                    verticalScrollBar.unitIncrement = zoomScaled(16, scale)
                    horizontalScrollBar.unitIncrement = zoomScaled(16, scale)
                }
            } else {
                null
            }
        val sourceContainer = scroll ?: body
        if (summaryTab == null) {
            summaryScroll = null
            deck = null
            north = header
            add(header, BorderLayout.NORTH)
            add(sourceContainer, BorderLayout.CENTER)
        } else {
            summaryScroll =
                JBScrollPane(summaryTab.body).apply {
                    border = null
                    isOpaque = false
                    viewport.isOpaque = false
                    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
                    verticalScrollBar.unitIncrement = zoomScaled(16, scale)
                }
            val tabsDeck = TabDeckPanel(sourceContainer, summaryScroll).also { it.active = activeTabState }
            deck = tabsDeck
            val sourceBtn = tabButton(summaryTab.sourceLabel, "atom-preview-tab-source", scale)
            val summaryBtn = tabButton(InsightBundle.message("atoms.preview.tab.summary"), "atom-preview-tab-summary", scale)
            ButtonGroup().apply {
                add(sourceBtn)
                add(summaryBtn)
            }
            sourceBtn.isSelected = activeTabState == AtomPreviewTab.SOURCE
            summaryBtn.isSelected = activeTabState == AtomPreviewTab.SUMMARY

            fun switchTo(tab: AtomPreviewTab) {
                if (activeTabState == tab) return
                activeTabState = tab
                tabsDeck.active = tab
                revalidate()
                repaint()
                onTabChanged?.invoke(tab)
            }
            sourceBtn.addActionListener { switchTo(AtomPreviewTab.SOURCE) }
            summaryBtn.addActionListener { switchTo(AtomPreviewTab.SUMMARY) }
            val tabsStrip =
                JPanel(FlowLayout(FlowLayout.LEFT, zoomScaled(CONTENT_GAP, scale), 0)).apply {
                    name = "atom-preview-tabs"
                    isOpaque = false
                    border =
                        JBUI.Borders.compound(
                            pixelBorder(0, 0, zoomScaled(CARD_PADDING, scale), 0),
                            JBUI.Borders.customLineBottom(JBColor.border()),
                        )
                    add(sourceBtn)
                    add(summaryBtn)
                }
            north =
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(header, BorderLayout.NORTH)
                    add(tabsStrip, BorderLayout.SOUTH)
                }
            add(north, BorderLayout.NORTH)
            add(tabsDeck, BorderLayout.CENTER)
        }
        if (resize != null) {
            // The grip is the card's accent edge: drag it to widen the card, double-click it to fit the content again.
            val grip =
                PreviewResizeGrip("atom-card-grip", { true }, resize.drag).apply {
                    preferredSize = Dimension(JBUI.scale(GRIP_WIDTH), 0)
                    toolTipText = InsightBundle.message("atoms.preview.resize")
                    addMouseListener(
                        object : MouseAdapter() {
                            override fun mouseClicked(e: MouseEvent) {
                                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) resize.reset()
                            }
                        },
                    )
                }
            add(grip, BorderLayout.WEST)
        }
    }

    private fun tabButton(
        text: String,
        buttonName: String,
        scale: Double,
    ): JToggleButton {
        val baseFont = JBFont.small().zoomed(scale)
        val boldFont = JBFont.small().asBold().zoomed(scale)
        return object : JToggleButton(text) {
            private var hovered = false

            init {
                name = buttonName
                isOpaque = false
                isContentAreaFilled = false
                isBorderPainted = false
                isFocusPainted = false
                isFocusable = true
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                border = pixelBorder(zoomScaled(3, scale), zoomScaled(6, scale), zoomScaled(5, scale), zoomScaled(6, scale))
                font = baseFont
                foreground = UIUtil.getContextHelpForeground()
                addMouseListener(
                    object : MouseAdapter() {
                        override fun mouseEntered(e: MouseEvent) {
                            hovered = true
                            repaint()
                        }

                        override fun mouseExited(e: MouseEvent) {
                            hovered = false
                            repaint()
                        }
                    },
                )
                addChangeListener {
                    val targetFont = if (isSelected) boldFont else baseFont
                    if (font != targetFont) {
                        font = targetFont
                        revalidate()
                    }
                    repaint()
                }
            }

            override fun paintComponent(g: Graphics) {
                foreground = if (isSelected || hovered) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
                super.paintComponent(g)
                if (isSelected) {
                    val barHeight = zoomScaled(2, scale).coerceAtLeast(1)
                    g.color = JBUI.CurrentTheme.Focus.focusColor()
                    g.fillRect(0, height - barHeight, width, barHeight)
                }
            }
        }
    }

    private fun notifyWidthChange() {
        val w = width
        if (w <= 0 || w == lastNotifiedWidth) return
        lastNotifiedWidth = w
        summaryTab?.onWidth?.invoke((w - scrollableChromeWidth(scale)).coerceAtLeast(1))
    }

    override fun setBounds(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        val resized = width != this.width
        super.setBounds(x, y, width, height)
        if (resized) {
            notifyWidthChange()
            if (activeTabState == AtomPreviewTab.SUMMARY) revalidate()
        }
    }

    override fun doLayout() {
        notifyWidthChange()
        super.doLayout()
    }

    /** The height its body can take before the card scrolls, below its header (and tabs when present). */
    fun bodyRoom(): Int = maxHeight().coerceAtLeast(minHeight) - insets.top - insets.bottom - north.preferredSize.height

    override fun getPreferredSize(): Dimension {
        notifyWidthChange()
        val preferred = super.getPreferredSize()
        val content =
            if (activeTabState == AtomPreviewTab.SUMMARY && summaryScroll != null) {
                preferred.height
            } else if (naturalBodyHeight != null) {
                val chrome = preferred.height - body.preferredSize.height
                chrome + naturalBodyHeight.invoke()
            } else {
                // A horizontal bar for long lines takes room below the code.
                val viewport = scroll!!.viewport
                val wide = viewport.width > 0 && body.preferredSize.width > viewport.width
                preferred.height + if (wide) scroll.horizontalScrollBar.preferredSize.height else 0
            }
        val cap = maxHeight().coerceAtLeast(minHeight)
        return Dimension(preferred.width, content.coerceAtMost(cap))
    }

    /**
     * Keeps both tab components attached in the Swing hierarchy (so hover-exit tracking and pooled native viewers
     * stay alive across switches) while measuring and laying out only the active tab's child.
     */
    private class TabDeckPanel(
        private val sourceComponent: JComponent,
        private val summaryComponent: JComponent,
    ) : JPanel() {
        var active: AtomPreviewTab = AtomPreviewTab.SOURCE
            set(value) {
                if (field == value) return
                field = value
                syncVisibility()
                revalidate()
                repaint()
            }

        init {
            isOpaque = false
            layout =
                object : LayoutManager {
                    override fun addLayoutComponent(
                        name: String?,
                        comp: Component?,
                    ) {}

                    override fun removeLayoutComponent(comp: Component?) {}

                    override fun preferredLayoutSize(parent: Container): Dimension = activeChild().preferredSize

                    override fun minimumLayoutSize(parent: Container): Dimension = activeChild().minimumSize

                    override fun layoutContainer(parent: Container) {
                        val child = activeChild()
                        child.setBounds(0, 0, parent.width, parent.height)
                        child.validate()
                    }
                }
            add(sourceComponent)
            add(summaryComponent)
            syncVisibility()
        }

        private fun activeChild(): JComponent = if (active == AtomPreviewTab.SUMMARY) summaryComponent else sourceComponent

        private fun syncVisibility() {
            sourceComponent.isVisible = active == AtomPreviewTab.SOURCE
            summaryComponent.isVisible = active == AtomPreviewTab.SUMMARY
        }
    }

    companion object {
        const val GRIP_WIDTH = 5
    }
}

/**
 * The source cards of the Atoms view's margin: a summary sentence's cited snippet, a whole file's source or diff, or every
 * file of a topic. Each is built at the margin note's [scale], with its cited rows highlighted, and never grows taller than
 * [maxHeight] (it scrolls instead). Code and diffs navigate to the IDE like the document's own.
 *
 * Whole files and diffs use [nativeViewers], the IDE's own viewers, when given and able to show the file; snippets, and
 * every card without them, paint their rows, so cited rows stay highlighted.
 */
internal class AtomSourceCards(
    private val project: Project?,
    private val highlights: SourceSyntaxHighlights?,
    private val openFile: ((String) -> Unit)? = null,
    private val indexes: AtomSourceIndexCache = AtomSourceIndexCache(),
    private val nativeViewers: ((ReviewSource) -> JComponent)? = null,
    private val resize: AtomCardResize? = null,
    private val installFileMenu: ((JComponent, ReviewSource) -> Unit)? = null,
    private val summaryPane: ((String, Int, String?, List<String>) -> AtomSummaryPane?)? = null,
    private val onSummaryRendered: (() -> Unit)? = null,
    private val onSourceRendered: ((JComponent) -> Unit)? = null,
    private val maxHeight: () -> Int,
) : Disposable {
    private val viewers = ViewerLru<ViewerKey, JComponent>(KEPT_VIEWERS)
    private val activeViewers = HashSet<ViewerKey>()
    private val sourceLoads = mutableMapOf<JPanel, Future<*>>()
    private var sourceWorker: ExecutorService? = null

    /** The rows [rows] stand for in [file], each window padded with a little context, separated by "…". */
    fun snippet(
        file: ReviewSource,
        rows: AtomSentenceRows,
        title: String,
        sentence: String?,
        width: Int,
        scale: Double,
        chat: JComponent? = null,
    ): AtomSourceCard {
        activeViewers.clear()

        fun snippetBody(index: TextLineIndex?): JComponent =
            column(scale).apply {
                val total = if (file is PatchSource) indexes.patchIndex(file).lineCount else index?.lineCount ?: 0
                val windows = snippetWindows(rows.rows, ATOM_SNIPPET_CONTEXT, total, rows.bounds)
                val highlighted = rowSet(rows.rows)
                if (windows.isEmpty()) add(hint(InsightBundle.message("atoms.preview.no.source"), scale))
                windows.forEachIndexed { i, window ->
                    if (i > 0) add(hint("…", scale))
                    add(paintedView(file, window, highlighted, scale, index))
                }
            }
        val body =
            if (file.textNeedsMaterialization) {
                deferredSource(file, scale, ::snippetBody)
            } else {
                snippetBody(if (file is PatchSource) null else indexes.textIndex(file))
            }
        val facts =
            listOf(
                dim(
                    "${file.path} · ${rowsLabel(
                        rows.rows,
                        rows.kind,
                    )}${if (rows.wholeUnit) " · " + InsightBundle.message("atoms.preview.whole.unit") else ""}",
                    scale,
                ),
            )
        val header =
            header(
                title(title, null, scale),
                facts,
                listOfNotNull(chat, openButton(file, scale)),
                listOfNotNull(sentence?.let { wrapped(it.trim(), width, JBFont.label().deriveFont(Font.ITALIC), scale) }),
                scale,
            )
        return card(header, body, null, { wantedWidth(body, scale, file is PatchSource) }, scale).apply { name = "atom-snippet" }
    }

    /** The whole of [file]: its complete source or its diff, with an optional Summary tab when [summary] is given. */
    fun file(
        file: ReviewSource,
        width: Int,
        scale: Double,
        summary: String? = null,
        summaryLabel: String = InsightBundle.message("atoms.preview.summary.file"),
        chat: JComponent? = null,
        initialTab: AtomPreviewTab = AtomPreviewTab.SOURCE,
        onTabChanged: ((AtomPreviewTab) -> Unit)? = null,
    ): AtomSourceCard {
        activeViewers.clear()
        val name = file.path.substringAfterLast('/')
        val parent = file.path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
        val title = title(name, sourceFileIcon(name), scale).apply { showSourcePath(file.path, openFile) }
        val header =
            header(
                title,
                listOfNotNull(parent?.let { dim("$it/", scale) }) + sourceFileCountFacts(file, scale, indexes) +
                    dim(
                        (
                            listOf(
                                InsightBundle.message(if (file is PatchSource) "atoms.preview.whole.diff" else "atoms.preview.whole.file"),
                            ) +
                                file.facts
                        ).joinToString(" · "),
                        scale,
                    ),
                listOfNotNull(chat, openButton(file, scale)),
                emptyList(),
                scale,
            )
        val tab = summaryTab(summary, summaryLabel, "atom-file-summary", width, scale, listOf(file), file.path)
        if (file.textNeedsMaterialization) {
            val body = DeferredWholeFile(file, scale)
            return card(header, body.component, body::naturalHeight, body::wantedWidth, scale, tab, initialTab, onTabChanged).apply {
                this.name = "atom-file"
            }
        }
        val native = nativeViewer(file, scale)
        val body = native ?: column(scale).apply { add(wholeView(file, scale)) }
        val naturalHeight = native?.let { { SourcePreviewViewers.naturalHeight(it) } }
        val wanted =
            if (native != null) {
                nativeWantedWidth(native, scale, file is PatchSource)
            } else {
                wantedWidth(body, scale, file is PatchSource)
            }
        return card(header, body, naturalHeight, { wanted }, scale, tab, initialTab, onTabChanged).apply {
            this.name = "atom-file"
        }
    }

    /**
     * Every file of a topic, a page of [FILES_PAGE] at a time behind a "Show N more files" link; views materialize on demand.
     * The files share the card's height: a lone file can fill it, and with many each is a block of at least
     * [FILE_BLOCK_MAX_HEIGHT] that scrolls on its own, so one long file leaves room for the others.
     * When [topicSummary] is present, adds a Summary tab.
     */
    fun files(
        title: String,
        subtitle: String,
        files: List<ReviewSource>,
        width: Int,
        scale: Double,
        topicSummary: String? = null,
        summaryLabel: String = InsightBundle.message("atoms.preview.summary.topic"),
        initialTab: AtomPreviewTab = AtomPreviewTab.SOURCE,
        onTabChanged: ((AtomPreviewTab) -> Unit)? = null,
        chat: JComponent? = null,
        unitsByPath: Map<String, List<AtomUnit>> = emptyMap(),
        onWantedWidthChanged: (() -> Unit)? = null,
    ): AtomSourceCard {
        activeViewers.clear()
        val header =
            header(
                wrapped(title, width, JBFont.label().asBold(), scale),
                listOf(dim(subtitle, scale)),
                listOfNotNull(chat),
                emptyList(),
                scale,
            )
        val body =
            TopicFilesBody(
                files,
                scale,
                maxHeight,
                { file, s, cap, onWidth -> fileBlock(file, unitsByPath[file.path].orEmpty(), s, cap, onWidth) },
                ::fileTitle,
                onWantedWidthChanged,
            )
        val tab = summaryTab(topicSummary, summaryLabel, "atom-topic-summary", width, scale, files)
        return card(header, body.component, null, { body.wantedWidth }, scale, tab, initialTab, onTabChanged).apply {
            name = "atom-files"
            body.attach(this)
        }
    }

    /** Releases the viewers the last card used and has not kept for the next. */
    fun released(card: JComponent) {
        if (card !is AtomSourceCard) return
        sourceLoads.entries.removeIf { (component, task) ->
            if (!SwingUtilities.isDescendingFrom(component, card)) return@removeIf false
            task.cancel(true)
            true
        }
        viewers.trim(activeViewers)
    }

    override fun dispose() {
        sourceLoads.values.forEach { it.cancel(true) }
        sourceLoads.clear()
        sourceWorker?.shutdownNow()
        viewers.clear()
        activeViewers.clear()
    }

    /** One topic file as a bordered block under its title, no taller than [blockCap], and the width it wants. */
    private fun fileBlock(
        file: ReviewSource,
        units: List<AtomUnit>,
        scale: Double,
        blockCap: () -> Int,
        onWidth: (Int) -> Unit,
    ): Pair<JComponent, Int> {
        val title = fileTitle(file, scale)
        val cap = { (blockCap() - title.preferredSize.height - 2).coerceAtLeast(zoomScaled(MIN_HEIGHT, scale) / 2) }

        fun capped(
            body: JComponent,
            naturalHeight: () -> Int,
        ) = object : JPanel(BorderLayout()) {
            override fun getPreferredSize() = Dimension(zoomScaled(200, scale), naturalHeight().coerceAtMost(cap()))
        }.apply {
            isOpaque = false
            add(body, BorderLayout.CENTER)
        }

        fun cappedScroll(view: JComponent) =
            object : JBScrollPane(view) {
                override fun getPreferredSize(): Dimension {
                    val wide = viewport.width > 0 && view.preferredSize.width > viewport.width
                    val bar = if (wide) horizontalScrollBar.preferredSize.height else 0
                    return Dimension(zoomScaled(200, scale), (view.preferredSize.height + bar).coerceAtMost(cap()))
                }
            }.apply {
                border = null
                isOpaque = false
                viewport.isOpaque = false
                verticalScrollBar.unitIncrement = zoomScaled(16, scale)
                horizontalScrollBar.unitIncrement = zoomScaled(16, scale)
            }
        val (content, wanted) =
            if (units.isNotEmpty()) {
                fun unitsBody(index: TextLineIndex?): JComponent =
                    column(scale).apply {
                        val total = if (file is PatchSource) indexes.patchIndex(file).lineCount else index?.lineCount ?: 0
                        val windows =
                            mergeRows(
                                units.flatMap { unit ->
                                    snippetWindows(unitRows(unit), ATOM_SNIPPET_CONTEXT, total, contextBounds(unit))
                                },
                            )
                        if (windows.isEmpty()) add(hint(InsightBundle.message("atoms.preview.no.source"), scale))
                        windows.forEachIndexed { i, window ->
                            if (i > 0) add(hint("…", scale))
                            add(paintedView(file, window, emptySet(), scale, index))
                        }
                    }
                if (file.textNeedsMaterialization) {
                    var loaded: JComponent? = null
                    val deferred =
                        deferredSource(file, scale, { index -> unitsBody(index).also { loaded = it } }) {
                            loaded?.let { onWidth(wantedWidth(it, scale, false)) }
                        }
                    cappedScroll(deferred) to wantedWidth(deferred, scale, false)
                } else {
                    val view = unitsBody(if (file is PatchSource) null else indexes.textIndex(file))
                    cappedScroll(view) to wantedWidth(view, scale, file is PatchSource)
                }
            } else {
                val native = if (file.textNeedsMaterialization) null else nativeViewer(file, scale)
                when {
                    file.textNeedsMaterialization -> {
                        val body = DeferredWholeFile(file, scale) { onWidth(it.wantedWidth()) }
                        capped(body.component, body::naturalHeight) to body.wantedWidth()
                    }
                    native != null ->
                        capped(native) { SourcePreviewViewers.naturalHeight(native) } to
                            nativeWantedWidth(native, scale, file is PatchSource)
                    else -> {
                        val view = wholeView(file, scale)
                        cappedScroll(view) to wantedWidth(view, scale, file is PatchSource)
                    }
                }
            }
        val block =
            JPanel(BorderLayout()).apply {
                name = "atom-file-block:${file.path}"
                isOpaque = false
                border = JBUI.Borders.customLine(JBColor.border(), 1)
                add(title, BorderLayout.NORTH)
                add(content, BorderLayout.CENTER)
            }
        installFileMenu?.invoke(block, file)
        return block to wanted
    }

    private fun fileTitle(
        file: ReviewSource,
        scale: Double,
    ): JComponent =
        SourceFileTitleBar(file.path, file.path, sourceFileCountFacts(file, scale, indexes), scale, openFile).also {
            installFileMenu?.invoke(it, file)
        }

    private fun nativeViewer(
        file: ReviewSource,
        scale: Double,
    ): JComponent? {
        if (nativeViewers == null || !SourcePreviewViewers.supports(file)) return null
        val key = ViewerKey(file.path, file.fingerprint)
        activeViewers += key
        return viewers.getOrCreate(key) { nativeViewers.invoke(file) }.also { SourcePreviewViewers.zoom(it, scale) }
    }

    /** The painted or native body of a whole-file preview, once its snapshot has been read. */
    private inner class DeferredWholeFile(
        file: ReviewSource,
        private val scale: Double,
        onLoaded: (DeferredWholeFile) -> Unit = {},
    ) {
        private var viewer: JComponent? = null
        private var painted: JComponent? = null
        val component =
            deferredSource(file, scale, { index ->
                val snapshot =
                    object : ReviewSource by file {
                        override val text: String = index.text
                    }
                nativeViewer(snapshot, scale)?.also { viewer = it } ?: paintedView(snapshot, null, emptySet(), scale).let { view ->
                    JBScrollPane(view).apply {
                        border = null
                        verticalScrollBar.unitIncrement = zoomScaled(16, scale)
                        horizontalScrollBar.unitIncrement = zoomScaled(16, scale)
                        painted = view
                    }
                }
            }) { onLoaded(this) }

        fun naturalHeight(): Int =
            viewer?.let(SourcePreviewViewers::naturalHeight) ?: painted?.preferredSize?.height ?: component.preferredSize.height

        fun wantedWidth(): Int = viewer?.let { nativeWantedWidth(it, scale, false) } ?: wantedWidth(painted ?: component, scale, false)
    }

    private fun deferredSource(
        file: ReviewSource,
        scale: Double,
        render: (TextLineIndex) -> JComponent,
        onLoaded: () -> Unit = {},
    ): JComponent {
        indexes.cachedTextIndex(file)?.let { return render(it) }
        val placeholder =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                add(hint(InsightBundle.message("atoms.preview.loading.source"), scale), BorderLayout.CENTER)
            }
        val worker =
            sourceWorker ?: AppExecutorUtil.createBoundedApplicationPoolExecutor("Insight Atoms Source Preview", 1).also {
                sourceWorker = it
            }
        sourceLoads[placeholder] =
            worker.submit {
                val index =
                    try {
                        indexes.textIndex(file) { Thread.currentThread().isInterrupted }
                    } catch (e: IOException) {
                        logger<AtomSourceCards>().warn("Cannot load captured source for ${file.path}", e)
                        null
                    } catch (_: ProcessCanceledException) {
                        return@submit
                    } catch (_: CancellationException) {
                        return@submit
                    }
                SwingUtilities.invokeLater {
                    if (sourceLoads.remove(placeholder) == null || project?.isDisposed == true) return@invokeLater
                    placeholder.removeAll()
                    val body = index?.let(render) ?: hint(InsightBundle.message("atoms.preview.no.text"), scale)
                    placeholder.componentPopupMenu?.let { installAtomsEntryMenu(body, it) }
                    placeholder.add(body, BorderLayout.CENTER)
                    placeholder.revalidate()
                    placeholder.repaint()
                    onLoaded()
                    onSourceRendered?.invoke(body)
                }
            }
        return placeholder
    }

    /** How wide a native viewer would like to be: its longest line for a source, the widest diff otherwise. */
    private fun nativeWantedWidth(
        viewer: JComponent,
        scale: Double,
        diff: Boolean,
    ): Int {
        val most = zoomScaled(if (diff) DIFF_MAX_WIDTH else SOURCE_MAX_WIDTH, scale)
        val natural = SourcePreviewViewers.naturalWidth(viewer) ?: return most
        return (natural + chromeWidth(scale)).coerceAtMost(most)
    }

    /** How wide a card would like to be to show [body]'s longest line. */
    private fun wantedWidth(
        body: JComponent,
        scale: Double,
        diff: Boolean,
    ): Int =
        (body.preferredSize.width + scrollableChromeWidth(scale))
            .coerceAtMost(zoomScaled(if (diff) DIFF_MAX_WIDTH else SOURCE_MAX_WIDTH, scale))

    /** The whole file or diff, painted; a long diff shows a page of lines at a time. */
    private fun wholeView(
        file: ReviewSource,
        scale: Double,
    ): JComponent {
        if (file !is PatchSource) return paintedView(file, null, emptySet(), scale)
        val index = indexes.cachedPatchIndex(file)
        var limit = PatchView.MAX_LINES
        val initial = PatchView(file.patch, 0, scale, maxLines = limit, index = index).apply { enableNavigation(project, file) }
        if (initial.hiddenLines <= 0) return initial
        val container = JPanel(VerticalLayout(0)).apply { isOpaque = false }

        fun render(patchView: PatchView) {
            container.removeAll()
            container.add(patchView)
            val hidden = patchView.hiddenLines
            if (hidden > 0) {
                val actions =
                    JPanel(FlowLayout(FlowLayout.LEFT, zoomScaled(ACTION_GAP, scale), 0)).apply {
                        isOpaque = false
                        add(
                            ActionLink(
                                when {
                                    hidden > PatchView.MAX_LINES ->
                                        InsightBundle.message(
                                            "atoms.preview.diff.more.remaining",
                                            PatchView.MAX_LINES.toString(),
                                            hidden.toString(),
                                        )
                                    hidden == 1 -> InsightBundle.message("atoms.preview.diff.more.one")
                                    else -> InsightBundle.message("atoms.preview.diff.more.many", hidden.toString())
                                },
                            ) {
                                limit += PatchView.MAX_LINES
                                val next =
                                    PatchView(
                                        file.patch,
                                        0,
                                        scale,
                                        maxLines = limit,
                                        index = indexes.cachedPatchIndex(file) ?: index,
                                    ).apply {
                                        enableNavigation(project, file)
                                    }
                                render(next)
                                container.revalidate()
                                container.repaint()
                            }.apply {
                                name = "atom-diff-more"
                                font = JBFont.small().zoomed(scale)
                            },
                        )
                        if (openFile != null) {
                            add(
                                ActionLink(InsightBundle.message("atoms.preview.diff.open.full")) { openFile.invoke(file.path) }.apply {
                                    name = "atom-diff-open"
                                    font = JBFont.small().zoomed(scale)
                                },
                            )
                        }
                    }
                container.add(actions)
            }
        }
        render(initial)
        return container
    }

    /** Painted rows of [file]: all of it for a null [window], else the rows of [window] with [highlighted] rows marked. */
    private fun paintedView(
        file: ReviewSource,
        window: IntRange?,
        highlighted: Set<Int>,
        scale: Double,
        textIndex: TextLineIndex? = null,
    ): JComponent {
        if (file is PatchSource) {
            if (window == null) return wholeView(file, scale)
            val index = indexes.patchIndex(file)
            return PatchView(file.patch, 0, scale, window, highlighted, maxLines = window.count(), index = index).apply {
                enableNavigation(project, file)
            }
        }
        val text = textIndex?.text ?: file.text ?: return hint(InsightBundle.message("atoms.preview.no.text"), scale)
        if (window == null) {
            return SourceTextView(text, 0, scale, firstLine = 1, digits = 0).apply {
                highlightedLines = highlighted
                enableNavigation(project, file.path, text, file.absolutePath)
                highlights?.attach(file.path, text, this)
            }
        }
        val index = checkNotNull(textIndex)
        val slice = index.slice(window)
        return SourceTextView(slice, 0, scale, firstLine = window.first, digits = lineDigits(index.lineCount)).apply {
            highlightedLines = highlighted
            enableNavigation(project, file.path, text, file.absolutePath)
            highlights?.attach(file.path, slice, this)
        }
    }

    private fun column(scale: Double) =
        JPanel(VerticalLayout(zoomScaled(CONTENT_GAP, scale))).apply {
            isOpaque = false
        }

    private fun card(
        header: JComponent,
        body: JComponent,
        naturalBodyHeight: (() -> Int)?,
        wantedWidth: () -> Int,
        scale: Double,
        summaryTab: SummaryTab? = null,
        initialTab: AtomPreviewTab = AtomPreviewTab.SOURCE,
        onTabChanged: ((AtomPreviewTab) -> Unit)? = null,
    ) = AtomSourceCard(
        header,
        body,
        naturalBodyHeight,
        wantedWidth,
        maxHeight,
        zoomScaled(MIN_HEIGHT, scale),
        resize,
        scale,
        summaryTab,
        initialTab,
        onTabChanged,
    )

    private fun summaryTab(
        summary: String?,
        label: String,
        componentName: String,
        width: Int,
        scale: Double,
        files: List<ReviewSource>,
        path: String? = null,
    ): SummaryTab? {
        if (summary == null) return null
        val innerWidth = (width - scrollableChromeWidth(scale)).coerceAtLeast(1)
        val linked = summaryPane?.invoke(summary, innerWidth, path, files.map { it.path })
        val (text, wrapAt) =
            if (linked != null) {
                linked.onRendered = onSummaryRendered
                linked to linked::wrapAt
            } else {
                val plain =
                    WrappedText(summary, innerWidth).apply {
                        isEditable = false
                        isOpaque = false
                        lineWrap = true
                        wrapStyleWord = true
                        border = null
                    }
                plain to plain::wrapAt
            }
        text.name = componentName
        text.font = JBFont.label().forSummaryText().zoomed(scale)
        val body =
            WidthTrackingColumn(zoomScaled(CONTENT_GAP, scale), zoomScaled(16, scale)).apply {
                name = "atom-summary-body"
                add(dim(label, scale).apply { name = "$componentName-label" })
                add(text)
            }
        val sourceLabel =
            InsightBundle.message(
                if (files.firstOrNull() is PatchSource) "atoms.preview.tab.diff" else "atoms.preview.tab.source",
            )
        return SummaryTab(body, sourceLabel, wrapAt)
    }

    /** A card's header: [title] with [actions] at its end, a line of dimmed [facts], then any [extra] rows such as the sentence. */
    private fun header(
        title: JComponent,
        facts: List<JComponent>,
        actions: List<JComponent>,
        extra: List<JComponent>,
        scale: Double,
    ): JComponent =
        JPanel(VerticalLayout(zoomScaled(2, scale))).apply {
            name = "atom-card-header"
            isOpaque = false
            border = pixelBorder(0, 0, zoomScaled(CARD_PADDING, scale), 0)
            add(
                JPanel(BorderLayout(zoomScaled(ACTION_GAP, scale), 0)).apply {
                    isOpaque = false
                    add(title, BorderLayout.CENTER)
                    if (actions.isNotEmpty()) {
                        add(
                            JPanel(FlowLayout(FlowLayout.RIGHT, zoomScaled(CONTENT_GAP, scale), 0)).apply {
                                isOpaque = false
                                actions.forEach(::add)
                            },
                            BorderLayout.EAST,
                        )
                    }
                },
            )
            if (facts.isNotEmpty()) {
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, zoomScaled(6, scale), 0)).apply {
                        name = "atom-card-facts"
                        isOpaque = false
                        facts.forEach(::add)
                    },
                )
            }
            extra.forEach(::add)
        }

    private fun title(
        text: String,
        icon: Icon?,
        scale: Double,
    ) = label(text, JBFont.label().asBold(), null, scale).apply {
        name = "atom-card-title"
        this.icon = icon
    }

    private fun openButton(
        file: ReviewSource,
        scale: Double,
    ): JComponent? {
        val open = openFile ?: return null
        return InplaceButton(
            IconButton(
                InsightBundle.message(if (file is PatchSource) "atoms.preview.diff.open" else "atoms.preview.source.open"),
                AllIcons.Actions.EditSource,
                AllIcons.Actions.EditSource,
            ),
        ) { open(file.path) }.apply {
            name = "atom-card-open"
            cursor = Cursor.getDefaultCursor()
            // Icons keep their size; the button only keeps clear of the scaled title.
            border = pixelBorder(0, zoomScaled(2, scale), 0, 0)
        }
    }

    private fun label(
        text: String,
        font: Font,
        color: Color?,
        scale: Double,
    ) = JLabel(text).apply {
        this.font = font.zoomed(scale)
        color?.let { foreground = it }
        toolTipText = text
    }

    private fun dim(
        text: String,
        scale: Double,
    ) = label(text, JBFont.small(), UIUtil.getContextHelpForeground(), scale)

    private fun wrapped(
        text: String,
        width: Int,
        font: Font,
        scale: Double,
    ): JComponent =
        WrappedText(text, (width - zoomScaled(DocumentColumnsPanel.NOTE_INSET + 2 * CARD_PADDING, scale)).coerceAtLeast(1)).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = null
            this.font = font.zoomed(scale)
        }

    private fun hint(
        text: String,
        scale: Double,
    ) = label(text, JBFont.small(), UIUtil.getContextHelpForeground(), scale).apply { toolTipText = null }

    private data class ViewerKey(
        val path: String,
        val fingerprint: String,
    )

    companion object {
        /** Files a topic's card builds before its "Show more" link. */
        const val FILES_PAGE = 20

        /** Files materialized immediately per page; the rest wait until scrolled near or clicked. */
        const val INITIAL_FILES = 3

        /** A topic file's block is at most this tall, and scrolls beyond it. */
        const val FILE_BLOCK_MAX_HEIGHT = 320

        /** Native viewers kept for cards that are no longer shown. */
        const val KEPT_VIEWERS = 4

        /** The widest a card asks to be for a diff, and for source, at 100%. */
        const val DIFF_MAX_WIDTH = TreeSourcePreviewController.DIFF_MAX_WIDTH
        const val SOURCE_MAX_WIDTH = TreeSourcePreviewController.SOURCE_MAX_WIDTH
        private const val MIN_HEIGHT = 120
    }
}
