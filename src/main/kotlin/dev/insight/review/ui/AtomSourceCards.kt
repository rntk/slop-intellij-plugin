package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.review.PatchSource
import dev.insight.review.RadarSeries
import dev.insight.review.ReviewSource
import dev.insight.review.patchLineCounts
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
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.IdentityHashMap
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SwingUtilities
import javax.swing.border.MatteBorder
import javax.swing.event.ChangeListener

/**
 * Thread-safe cache of line indexes for source files and patches. Prewarmed off the EDT in [AtomsPanel] so hovering a
 * sentence or diff does not build whole-file indexes on the UI thread.
 */
internal class AtomSourceIndexCache {
    private val textIndexes = IdentityHashMap<String, TextLineIndex>()
    private val patchIndexes = IdentityHashMap<String, PatchLineIndex>()

    @Synchronized
    fun cachedTextIndex(text: String): TextLineIndex? = textIndexes[text]

    @Synchronized
    fun cachedPatchIndex(patch: String): PatchLineIndex? = patchIndexes[patch]

    fun textIndex(text: String): TextLineIndex {
        cachedTextIndex(text)?.let { return it }
        val built = TextLineIndex(text)
        synchronized(this) {
            return textIndexes.getOrPut(text) { built }
        }
    }

    fun patchIndex(patch: String): PatchLineIndex {
        cachedPatchIndex(patch)?.let { return it }
        val built = PatchLineIndex(patch)
        synchronized(this) {
            return patchIndexes.getOrPut(patch) { built }
        }
    }

    fun prewarm(
        files: List<ReviewSource>,
        cancelled: () -> Boolean = { false },
    ) {
        for (file in files) {
            if (cancelled()) return
            when (file) {
                is PatchSource -> patchIndex(file.patch)
                else -> file.text?.let(::textIndex)
            }
        }
    }

    @Synchronized
    fun clear() {
        textIndexes.clear()
        patchIndexes.clear()
    }
}

/** How the reader resizes an Atoms source card: by dragging its outer edge, or double-clicking it to size it to its content again. */
internal class AtomCardResize(
    val drag: (dx: Int, done: Boolean) -> Unit,
    val reset: () -> Unit,
)

/** Which tab of an Atoms preview card is shown when summaries are available alongside source or diff. */
internal enum class AtomPreviewTab { SOURCE, SUMMARY }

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
    private val sourceWantedWidth: Int,
    private val maxHeight: () -> Int,
    private val minHeight: Int,
    resize: AtomCardResize?,
    private val scale: Double,
    summaryBody: JComponent? = null,
    sourceTabLabel: String? = null,
    private val summaryWantedWidth: Int = 0,
    initialTab: AtomPreviewTab = AtomPreviewTab.SOURCE,
    private val onTabChanged: ((AtomPreviewTab) -> Unit)? = null,
    private val onWidthChange: ((Int) -> Unit)? = null,
) : JPanel(BorderLayout()) {
    /** The scroll pane around a painted source body; null for a native viewer. */
    val scroll: JBScrollPane?
    private val summaryScroll: JBScrollPane?
    private val north: JComponent
    private val deck: TabDeckPanel?
    private var activeTabState: AtomPreviewTab = if (summaryBody != null) initialTab else AtomPreviewTab.SOURCE
    private var lastNotifiedWidth = -1

    /** The active tab on this card; always [AtomPreviewTab.SOURCE] when no summary tab is present. */
    val activeTab: AtomPreviewTab get() = activeTabState

    /** How wide the card would like to be on screen for its active tab. */
    val wantedWidth: Int get() = if (activeTabState == AtomPreviewTab.SUMMARY) summaryWantedWidth else sourceWantedWidth

    init {
        background = UIUtil.getListBackground()
        val inner =
            pixelBorder(
                zoomScaled(4, scale),
                (zoomScaled(DocumentColumnsPanel.NOTE_INSET, scale) - if (resize != null) JBUI.scale(GRIP_WIDTH) else 0).coerceAtLeast(0),
                zoomScaled(4, scale),
                zoomScaled(4, scale),
            )
        border =
            if (resize == null) {
                JBUI.Borders.compound(MatteBorder(0, zoomScaled(2, scale), 0, 0, JBUI.CurrentTheme.Focus.focusColor()), inner)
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
        if (summaryBody == null) {
            summaryScroll = null
            deck = null
            north = header
            add(header, BorderLayout.NORTH)
            add(sourceContainer, BorderLayout.CENTER)
        } else {
            summaryScroll =
                JBScrollPane(summaryBody).apply {
                    border = null
                    isOpaque = false
                    viewport.isOpaque = false
                    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
                    verticalScrollBar.unitIncrement = zoomScaled(16, scale)
                }
            val tabsDeck = TabDeckPanel(sourceContainer, summaryScroll).also { it.active = activeTabState }
            deck = tabsDeck
            val sourceBtn = tabButton(sourceTabLabel ?: InsightBundle.message("atoms.preview.tab.source"), "atom-preview-tab-source", scale)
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
                JPanel(FlowLayout(FlowLayout.LEFT, zoomScaled(4, scale), 0)).apply {
                    name = "atom-preview-tabs"
                    isOpaque = false
                    border =
                        JBUI.Borders.compound(
                            pixelBorder(0, 0, zoomScaled(4, scale), 0),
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
                    toolTipText = "Drag to resize, double-click to fit the code"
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
        val chrome = zoomScaled(DocumentColumnsPanel.NOTE_INSET + 4 + 2, scale) + JBUI.scale(2)
        onWidthChange?.invoke((w - chrome - JBUI.scale(14)).coerceAtLeast(1))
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
    private val maxHeight: () -> Int,
) : Disposable {
    private val viewers = ViewerPool()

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
        viewers.begin()
        val total =
            when (file) {
                is PatchSource -> indexes.patchIndex(file.patch).lineCount
                else -> file.text?.let { indexes.textIndex(it).lineCount } ?: 0
            }
        val windows = snippetWindows(rows.rows, ATOM_SNIPPET_CONTEXT, total, rows.bounds)
        val highlighted = rowSet(rows.rows)
        val body = column(scale)
        if (windows.isEmpty()) body.add(hint("No source to show", scale))
        windows.forEachIndexed { index, window ->
            if (index > 0) body.add(hint("…", scale))
            body.add(paintedView(file, window, highlighted, scale))
        }
        val facts =
            listOf(dim("${file.path} · ${rowsLabel(rows.rows, rows.kind)}${if (rows.wholeUnit) " · whole unit" else ""}", scale))
        val header =
            header(
                title(title, null, scale),
                facts,
                listOfNotNull(chat, openButton(file, scale)),
                listOfNotNull(sentence?.let { wrapped(it.trim(), width, JBFont.label().deriveFont(Font.ITALIC), scale) }),
                scale,
            )
        return card(header, body, null, wantedWidth(body, scale, file is PatchSource), scale).apply { name = "atom-snippet" }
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
        viewers.begin()
        val name = file.path.substringAfterLast('/')
        val parent = file.path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
        val title = title(name, fileIcon(name), scale).apply { toolTipText = file.path }
        openOnDoubleClick(title, file)
        val header =
            header(
                title,
                listOfNotNull(parent?.let { dim("$it/", scale) }) + facts(file, scale) +
                    dim((listOf(if (file is PatchSource) "Whole diff" else "Whole file") + file.facts).joinToString(" · "), scale),
                listOfNotNull(chat, openButton(file, scale)),
                emptyList(),
                scale,
            )
        val summaryInnerWidth = (width - chromeWidth(scale) - JBUI.scale(14)).coerceAtLeast(1)
        val summaryView =
            summary?.let {
                summaryText(it, summaryInnerWidth, scale).also { view -> view.name = "atom-file-summary" }
            }
        val summaryBody =
            summaryView?.let { view ->
                WidthTrackingColumn(zoomScaled(4, scale), zoomScaled(16, scale)).apply {
                    this.name = "atom-summary-body"
                    add(dim(summaryLabel, scale).also { label -> label.name = "atom-file-summary-label" })
                    add(view)
                }
            }
        val sourceTabLabel = InsightBundle.message(if (file is PatchSource) "atoms.preview.tab.diff" else "atoms.preview.tab.source")
        val onWidthChange = summaryView?.let { view -> { w: Int -> view.wrapAt(w) } }
        val native = nativeViewer(file, scale)
        if (native != null) {
            return card(
                header,
                native,
                { SourcePreviewViewers.naturalHeight(native, file) },
                nativeWantedWidth(native, scale, file is PatchSource),
                scale,
                summaryBody = summaryBody,
                sourceTabLabel = sourceTabLabel,
                summaryWantedWidth = 0,
                initialTab = initialTab,
                onTabChanged = onTabChanged,
                onWidthChange = onWidthChange,
            ).apply { this.name = "atom-file" }
        }
        val body = column(scale)
        body.add(wholeView(file, scale))
        return card(
            header,
            body,
            null,
            wantedWidth(body, scale, file is PatchSource),
            scale,
            summaryBody = summaryBody,
            sourceTabLabel = sourceTabLabel,
            summaryWantedWidth = 0,
            initialTab = initialTab,
            onTabChanged = onTabChanged,
            onWidthChange = onWidthChange,
        ).apply { this.name = "atom-file" }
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
    ): AtomSourceCard {
        viewers.begin()
        val header =
            header(
                wrapped(title, width, JBFont.label().asBold(), scale),
                listOf(dim(subtitle, scale)),
                listOfNotNull(chat),
                emptyList(),
                scale,
            )
        val body = WidthTrackingColumn(zoomScaled(FILE_GAP, scale), zoomScaled(16, scale))
        var shown = 0
        var scrollPane: JBScrollPane? = null
        var materializing = false
        var wanted = 0
        var card: AtomSourceCard? = null
        val sharing = minOf(files.size, FILES_PAGE)
        val gap = zoomScaled(FILE_GAP, scale)
        val blockCap = {
            val room = card?.bodyRoom() ?: maxHeight()
            maxOf(zoomScaled(FILE_BLOCK_MAX_HEIGHT, scale), (room - gap * (sharing - 1)) / sharing)
        }

        class LazySlot(
            val file: ReviewSource,
            val panel: JPanel,
        ) {
            var materialized = false

            fun materialize(): Boolean {
                if (materialized) return false
                materialized = true
                panel.removeAll()
                panel.add(fileBlock(file, scale, blockCap).also { wanted = maxOf(wanted, it.second) }.first, BorderLayout.CENTER)
                panel.revalidate()
                panel.repaint()
                return true
            }
        }
        val lazySlots = mutableListOf<LazySlot>()

        fun materializeVisible() {
            val scroll = scrollPane ?: return
            if (materializing) return
            val viewRect = scroll.viewport.viewRect
            if (viewRect.height <= 0) return
            materializing = true
            try {
                val limitY = viewRect.y + viewRect.height + zoomScaled(PRELOAD_MARGIN, scale)
                var extraHeight = 0
                var changed = false
                for (slot in lazySlots) {
                    if (slot.materialized) continue
                    val slotHeight = slot.panel.height
                    if (slotHeight <= 0) break
                    if (slot.panel.y + extraHeight > limitY) break
                    if (slot.materialize()) {
                        val afterHeight = slot.panel.preferredSize.height
                        extraHeight += (afterHeight - slotHeight).coerceAtLeast(0)
                        changed = true
                    }
                }
                if (changed) {
                    body.revalidate()
                    body.repaint()
                }
            } finally {
                materializing = false
            }
        }

        fun showMore() {
            val more = body.components.lastOrNull()?.takeIf { it.name == "atom-files-more" }
            more?.let(body::remove)
            val next = files.subList(shown, minOf(files.size, shown + FILES_PAGE))
            next.forEachIndexed { index, file ->
                if (index < INITIAL_FILES) {
                    body.add(fileBlock(file, scale, blockCap).also { wanted = maxOf(wanted, it.second) }.first)
                } else {
                    val panel =
                        JPanel(BorderLayout()).apply {
                            name = "atom-file-slot"
                            isOpaque = false
                        }
                    val slot = LazySlot(file, panel)
                    val placeholder =
                        JPanel(BorderLayout()).apply {
                            isOpaque = false
                            border = JBUI.Borders.customLine(JBColor.border(), 1)
                            add(fileTitle(file, scale), BorderLayout.NORTH)
                            add(
                                ActionLink("Show file") {
                                    if (slot.materialize()) {
                                        body.revalidate()
                                        body.repaint()
                                    }
                                }.apply {
                                    name = "atom-file-show"
                                    font = JBFont.small().zoomed(scale)
                                    border = pixelBorder(zoomScaled(2, scale), zoomScaled(4, scale), zoomScaled(2, scale), 0)
                                },
                                BorderLayout.CENTER,
                            )
                        }
                    panel.add(placeholder, BorderLayout.CENTER)
                    lazySlots += slot
                    body.add(panel)
                }
            }
            shown += next.size
            val left = files.size - shown
            if (left > 0) {
                body.add(
                    ActionLink("Show ${pluralCount(minOf(left, FILES_PAGE), "more file")}${if (left > FILES_PAGE) " of $left" else ""}") {
                        showMore()
                    }.apply {
                        name = "atom-files-more"
                        font = JBFont.small().zoomed(scale)
                    },
                )
            }
            body.revalidate()
            body.repaint()
        }
        showMore()

        val summaryInnerWidth = (width - chromeWidth(scale) - JBUI.scale(14)).coerceAtLeast(1)
        val summaryView =
            topicSummary?.let {
                summaryText(it, summaryInnerWidth, scale).apply { name = "atom-topic-summary" }
            }
        val summaryBody =
            summaryView?.let { view ->
                WidthTrackingColumn(zoomScaled(4, scale), zoomScaled(16, scale)).apply {
                    name = "atom-summary-body"
                    add(dim(summaryLabel, scale).apply { name = "atom-topic-summary-label" })
                    add(view)
                }
            }
        val sourceTabLabel =
            InsightBundle.message(if (files.firstOrNull() is PatchSource) "atoms.preview.tab.diff" else "atoms.preview.tab.source")
        val onWidthChange = summaryView?.let { view -> { newWidth: Int -> view.wrapAt(newWidth) } }

        return card(
            header,
            body,
            null,
            wanted,
            scale,
            summaryBody = summaryBody,
            sourceTabLabel = sourceTabLabel,
            summaryWantedWidth = 0,
            initialTab = initialTab,
            onTabChanged = onTabChanged,
            onWidthChange = onWidthChange,
        ).apply {
            name = "atom-files"
            card = this
            scrollPane = scroll
            scroll!!.horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            scroll.viewport.addChangeListener(ChangeListener { materializeVisible() })
        }
    }

    /** Releases the viewers the last card used and has not kept for the next. */
    fun released(card: JComponent) {
        if (card is AtomSourceCard) viewers.trim()
    }

    override fun dispose() = viewers.dispose()

    /** One topic file as a bordered block under its title, no taller than [blockCap], and the width it wants. */
    private fun fileBlock(
        file: ReviewSource,
        scale: Double,
        blockCap: () -> Int,
    ): Pair<JComponent, Int> {
        val title = fileTitle(file, scale)
        val cap = { (blockCap() - title.preferredSize.height - 2).coerceAtLeast(zoomScaled(MIN_HEIGHT, scale) / 2) }
        val native = nativeViewer(file, scale)
        val content: JComponent
        val wanted: Int
        if (native != null) {
            content =
                object : JPanel(BorderLayout()) {
                    override fun getPreferredSize() =
                        Dimension(zoomScaled(200, scale), SourcePreviewViewers.naturalHeight(native, file).coerceAtMost(cap()))
                }.apply {
                    isOpaque = false
                    add(native, BorderLayout.CENTER)
                }
            wanted = nativeWantedWidth(native, scale, file is PatchSource)
        } else {
            val view = wholeView(file, scale)
            wanted = wantedWidth(view, scale, file is PatchSource)
            content =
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
        }
        val block =
            JPanel(BorderLayout()).apply {
                name = "atom-file-block:${file.path}"
                isOpaque = false
                border = JBUI.Borders.customLine(JBColor.border(), 1)
                add(title, BorderLayout.NORTH)
                add(content, BorderLayout.CENTER)
            }
        return block to wanted
    }

    /** A topic file's title bar: its path, with its added and removed lines for a diff; double-click opens it. */
    private fun fileTitle(
        file: ReviewSource,
        scale: Double,
    ): JComponent =
        JPanel(FlowLayout(FlowLayout.LEFT, zoomScaled(6, scale), 0)).apply {
            isOpaque = true
            background = TreeSourcePreviewPanel.headerColor
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    pixelBorder(zoomScaled(3, scale), zoomScaled(4, scale), zoomScaled(3, scale), zoomScaled(4, scale)),
                )
            val name = file.path.substringAfterLast('/')
            add(
                JLabel(file.path).apply {
                    icon = fileIcon(name)
                    font = JBFont.small().asBold().zoomed(scale)
                    toolTipText = file.path + if (openFile != null) " · Double-click to open" else ""
                    openOnDoubleClick(this, file)
                },
            )
            facts(file, scale).forEach(::add)
        }

    /** Added and removed lines of a diff, or a source's line count. */
    private fun facts(
        file: ReviewSource,
        scale: Double,
    ): List<JComponent> =
        if (file is PatchSource) {
            val (added, removed) = patchLineCounts(file.patch)
            listOf(
                colored("+$added", RadarChartPanel.color(RadarSeries.ADDED), scale),
                colored("−$removed", RadarChartPanel.color(RadarSeries.REMOVED), scale),
            )
        } else {
            listOfNotNull(file.text?.let { SourcePreviewViewers.lineCount(it) }?.let { dim(pluralCount(it, "line"), scale) })
        }

    private fun nativeViewer(
        file: ReviewSource,
        scale: Double,
    ): JComponent? {
        if (nativeViewers == null || !SourcePreviewViewers.supports(file)) return null
        return viewers.get(file) { nativeViewers.invoke(file) }.also { SourcePreviewViewers.zoom(it, scale) }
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
        (body.preferredSize.width + chromeWidth(scale) + JBUI.scale(14))
            .coerceAtMost(zoomScaled(if (diff) DIFF_MAX_WIDTH else SOURCE_MAX_WIDTH, scale))

    /** The card's own insets around its code. */
    private fun chromeWidth(scale: Double) = zoomScaled(DocumentColumnsPanel.NOTE_INSET + 4 + 2, scale) + JBUI.scale(2)

    /** The whole file or diff, painted; a long diff shows a page of lines at a time. */
    private fun wholeView(
        file: ReviewSource,
        scale: Double,
    ): JComponent {
        if (file !is PatchSource) return paintedView(file, null, emptySet(), scale)
        val index = indexes.cachedPatchIndex(file.patch)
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
                    JPanel(FlowLayout(FlowLayout.LEFT, zoomScaled(8, scale), 0)).apply {
                        isOpaque = false
                        add(
                            ActionLink(
                                "Show ${pluralCount(minOf(hidden, PatchView.MAX_LINES), "more line")}${if (hidden > PatchView.MAX_LINES) " of $hidden" else ""}",
                            ) {
                                limit += PatchView.MAX_LINES
                                val next =
                                    PatchView(
                                        file.patch,
                                        0,
                                        scale,
                                        maxLines = limit,
                                        index = indexes.cachedPatchIndex(file.patch) ?: index,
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
                                ActionLink("Open full diff") { openFile.invoke(file.path) }.apply {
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
    ): JComponent {
        if (file is PatchSource) {
            if (window == null) return wholeView(file, scale)
            val index = indexes.patchIndex(file.patch)
            return PatchView(file.patch, 0, scale, window, highlighted, maxLines = window.count(), index = index).apply {
                enableNavigation(project, file)
            }
        }
        val text = file.text ?: return hint("No source text", scale)
        if (window == null) {
            return SourceTextView(text, 0, scale, firstLine = 1, digits = 0).apply {
                highlightedLines = highlighted
                enableNavigation(project, file.path, text, file.absolutePath)
                highlights?.attach(file.path, text, this)
            }
        }
        val index = indexes.textIndex(text)
        val slice = index.slice(window)
        return SourceTextView(slice, 0, scale, firstLine = window.first, digits = lineDigits(index.lineCount)).apply {
            highlightedLines = highlighted
            enableNavigation(project, file.path, text, file.absolutePath)
            highlights?.attach(file.path, slice, this)
        }
    }

    private fun column(scale: Double) =
        JPanel(VerticalLayout(zoomScaled(4, scale))).apply {
            isOpaque = false
        }

    private fun card(
        header: JComponent,
        body: JComponent,
        naturalBodyHeight: (() -> Int)?,
        wantedWidth: Int,
        scale: Double,
        summaryBody: JComponent? = null,
        sourceTabLabel: String? = null,
        summaryWantedWidth: Int = 0,
        initialTab: AtomPreviewTab = AtomPreviewTab.SOURCE,
        onTabChanged: ((AtomPreviewTab) -> Unit)? = null,
        onWidthChange: ((Int) -> Unit)? = null,
    ) = AtomSourceCard(
        header,
        body,
        naturalBodyHeight,
        wantedWidth,
        maxHeight,
        zoomScaled(MIN_HEIGHT, scale),
        resize,
        scale,
        summaryBody,
        sourceTabLabel,
        summaryWantedWidth,
        initialTab,
        onTabChanged,
        onWidthChange,
    )

    private fun summaryText(
        text: String,
        width: Int,
        scale: Double,
    ) = WrappedText(text, width).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = null
        font = JBFont.label().forSummaryText().zoomed(scale)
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
            border = pixelBorder(0, 0, zoomScaled(4, scale), 0)
            add(
                JPanel(BorderLayout(zoomScaled(8, scale), 0)).apply {
                    isOpaque = false
                    add(title, BorderLayout.CENTER)
                    if (actions.isNotEmpty()) {
                        add(
                            JPanel(FlowLayout(FlowLayout.RIGHT, zoomScaled(4, scale), 0)).apply {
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
                if (file is PatchSource) "Open diff" else "Open in editor",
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

    private fun openOnDoubleClick(
        label: JLabel,
        file: ReviewSource,
    ) {
        val open = openFile ?: return
        label.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        label.toolTipText = "${file.path} · Double-click to open"
        label.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) open(file.path)
                }
            },
        )
    }

    private fun fileIcon(name: String): Icon? = runCatching { FileTypeManager.getInstance().getFileTypeByFileName(name).icon }.getOrNull()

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

    private fun colored(
        text: String,
        color: Color,
        scale: Double,
    ) = label(text, JBFont.small().asBold(), color, scale).apply { toolTipText = null }

    private fun wrapped(
        text: String,
        width: Int,
        font: Font,
        scale: Double,
    ): JComponent =
        WrappedText(text, (width - zoomScaled(DocumentColumnsPanel.NOTE_INSET + 8, scale)).coerceAtLeast(1)).apply {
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

    /** A column that takes the scroll pane's width, so its blocks scroll sideways on their own instead of the whole list. */
    private class WidthTrackingColumn(
        gap: Int,
        private val unit: Int,
    ) : JPanel(VerticalLayout(gap)),
        Scrollable {
        init {
            isOpaque = false
        }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(
            visibleRect: Rectangle,
            orientation: Int,
            direction: Int,
        ) = unit

        override fun getScrollableBlockIncrement(
            visibleRect: Rectangle,
            orientation: Int,
            direction: Int,
        ) = visibleRect.height

        override fun getScrollableTracksViewportWidth() = true

        override fun getScrollableTracksViewportHeight() = false
    }

    /**
     * Native viewers by file, kept while the card that uses them shows and for a few cards after, so hovering back and
     * forth, or zooming, which rebuilds the card, reuses them instead of creating editors again.
     */
    private class ViewerPool {
        private val viewers = LinkedHashMap<String, JComponent>(8, 0.75f, true)
        private val inUse = HashSet<String>()

        /** A new card starts: what the previous card used may be released once it is gone. */
        fun begin() = inUse.clear()

        fun get(
            file: ReviewSource,
            create: () -> JComponent,
        ): JComponent {
            inUse += file.path
            return viewers.getOrPut(file.path, create)
        }

        /** Releases the least recently used viewers no card uses, beyond [KEPT_VIEWERS]. */
        fun trim() {
            val idle = viewers.keys.filter { it !in inUse }
            for (path in idle.take((idle.size - KEPT_VIEWERS).coerceAtLeast(0))) {
                viewers.remove(path)?.let(::release)
            }
        }

        fun dispose() {
            viewers.values.forEach(::release)
            viewers.clear()
            inUse.clear()
        }

        private fun release(viewer: JComponent) {
            viewer.parent?.remove(viewer)
            (viewer as? Disposable)?.let(Disposer::dispose)
        }
    }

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
        private const val FILE_GAP = 8
        private const val PRELOAD_MARGIN = 120
        private const val MIN_HEIGHT = 120
    }
}
