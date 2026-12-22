package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.agent.SourceSide
import dev.insight.codereview.HeatBlock
import dev.insight.codereview.HeatBoardHit
import dev.insight.codereview.HeatFile
import dev.insight.codereview.searchHeatBoard
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.capturedSourcePick
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.ui.SearchPopupItem
import dev.insight.ui.SearchPopupText
import dev.insight.ui.showSearchPopup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Line2D
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/** What the heatmap knows about each block: scores and failures by [HeatBlock.id], and the threshold that marks a hit. */
internal data class HeatScores(
    val scores: Map<String, Double> = emptyMap(),
    val failures: Map<String, String> = emptyMap(),
    val threshold: Double = 0.5,
    /** The block a jump or click selected, by [HeatBlock.key]; outlined until another one is. */
    val current: String? = null,
    /** Blocks that have an existing chat conversation, by [HeatBlock.key]. */
    val chatted: Set<String> = emptySet(),
    /** The block whose chat is currently open in the dock, by [HeatBlock.key]. */
    val activeChat: String? = null,
)

/**
 * The heatmap read as its source: every file whole down the middle, each block tinted by how likely it is to match the
 * query, and a histogram rail on the right with one bar per block beside exactly its lines. Blocks below the threshold
 * keep only their gutter mark, so the hits stand out at any zoom.
 *
 * The document is laid out once at 100% and shown through a camera ([CameraCanvas]); file headers with the histogram's
 * ruler stick to the top and, like the bar labels, keep a readable size when zoomed out. Clicking a block focuses it.
 */
internal class CodeHeatmapDocumentPanel
    @JvmOverloads
    constructor(
        private val project: Project?,
        private val syntaxHighlights: SourceSyntaxHighlights?,
        private val onUseAsReference: ((HeatBlock) -> Unit)? = null,
        private val onChat: ((HeatBlock) -> Unit)? = null,
        private val openBlock: (HeatBlock) -> Unit,
    ) : CameraCanvas() {
        /** One file at 100%: its [section] (border, header band and code) and the source [view] inside it. */
        private class Laid(
            val file: HeatFile,
            val view: SourceTextView,
            val available: Boolean,
            val section: Rectangle,
            val codeTop: Int,
            var scroll: Int = 0,
        ) {
            /** The width of the code column inside the section's border. */
            val viewport: Int get() = section.width - 2

            /** How far the code runs past the column, in document pixels: what the file's horizontal scrollbar covers. */
            val overflow: Int get() = (view.width - viewport).coerceAtLeast(0)

            val blocks: List<HeatBlock> get() = if (available) file.blocks else emptyList()

            fun lineTop(line: Int) = codeTop + view.lineTop(line)

            fun blockTop(block: HeatBlock) = lineTop(block.lines.first)

            fun blockBottom(block: HeatBlock) = lineTop(block.lines.last) + view.rowHeight
        }

        private class FileView(
            val view: SourceTextView,
            val available: Boolean,
        )

        var files: List<HeatFile> = emptyList()
            private set
        private var laid: List<Laid> = emptyList()
        private val views = HashMap<Pair<String, String>, FileView>()
        private var documentSize = Dimension(0, 0)

        /** Horizontal scroll per file path, kept across relayouts. */
        private val scrolls = HashMap<String, Int>()

        /** One file's horizontal scrollbar as painted in the last frame, in screen pixels. */
        private class Scrollbar(
            val item: Laid,
            val track: Rectangle2D,
            val thumb: Rectangle2D,
        )

        private val scrollbars = mutableListOf<Scrollbar>()
        private var grabbed: Scrollbar? = null
        private var grabOffset = 0.0
        private var railX = 0
        private val railWidth = JBUI.scale(RAIL_WIDTH)
        private val headerFont = JBFont.label().asBold().forReviewName()
        private val factsFont = JBFont.small()
        private val headerHeight =
            maxOf(getFontMetrics(headerFont).height + JBUI.scale(8), JBUI.scale(24), getFontMetrics(factsFont).height + JBUI.scale(10))
        private var hovered: HeatBlock? = null
        private var heat = HeatScores()
        private var boardSearch: JBPopup? = null
        private val findButton =
            PillButton(
                InsightBundle.message("heat.board.find"),
                "heat-board-find",
                InsightBundle.message("heat.board.find.tooltip"),
                icon = AllIcons.Actions.Find,
            ) { openBoardSearch() }

        /** Header links drawn in the last frame, in screen pixels, with the file each opens. */
        private val links = mutableListOf<Pair<Rectangle2D, HeatFile>>()

        /** The screen area sticky headers covered in the last frame, which takes clicks instead of the code beneath. */
        private val headerAreas = mutableListOf<Pair<Rectangle2D, HeatFile>>()

        /** Inline chat buttons painted beside histogram bars in the last frame, in screen pixels. */
        private val chatButtons = mutableListOf<Pair<Rectangle2D, HeatBlock>>()

        /** Called when a click or jump selects a block, so the host can remember it as the current one. */
        var selected: ((HeatBlock) -> Unit)? = null

        override val contentSize: Dimension get() = documentSize

        /** A [reveal] asked for before the panel had a size, shown once it gets one. */
        private var pendingReveal: Rectangle? = null

        init {
            name = "code-heatmap-document"
            installContext()
            addComponentListener(
                object : ComponentAdapter() {
                    override fun componentResized(e: ComponentEvent) {
                        if (width <= 0 || height <= 0) return
                        pendingReveal?.let {
                            pendingReveal = null
                            focusOn(it, null)
                        }
                    }
                },
            )
        }

        /** What a context menu or the Context picker is opened for: a file's header, or a block taken as a unit. */
        private sealed interface Target {
            class File(
                val file: HeatFile,
            ) : Target

            class Block(
                val block: HeatBlock,
            ) : Target
        }

        private fun targetAt(screen: Point): Target? {
            headerAt(screen)?.let { return Target.File(it) }
            return blockAt(camera.toDocument(screen))?.let { Target.Block(it) }
        }

        /** The block the keyboard acts on: the selected one, else the hovered one, else the first visible file's header. */
        private fun focusedTarget(): Target? {
            val selected = files.asSequence().flatMap { it.blocks }.firstOrNull { it.key == heat.current }
            (selected ?: hovered)?.let { return Target.Block(it) }
            return headerAreas.firstOrNull()?.let { Target.File(it.second) }
        }

        private fun targetBounds(target: Target): Rectangle? {
            val area =
                when (target) {
                    is Target.File -> headerAreas.firstOrNull { it.second === target.file }?.first
                    is Target.Block -> blockBounds(target.block)?.let { camera.toScreen(it) }
                } ?: return null
            return area.bounds.intersection(Rectangle(0, 0, width, height)).takeIf { !it.isEmpty }
        }

        /**
         * Right-click on a file header, a block's code or the relevance rail, and the menu keys and Context shortcut on the selected
         * block, open Context… for the file or for the block as a unit; code also offers the IDE's navigation actions.
         */
        private fun installContext() {
            project ?: return
            addMouseListener(
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) = popup(e)

                    override fun mouseReleased(e: MouseEvent) = popup(e)

                    private fun popup(e: MouseEvent) {
                        if (!e.isPopupTrigger) return
                        requestFocusInWindow()
                        targetAt(e.point)?.let { showMenu(it, RelativePoint(e), locationAt(e.point)) }
                        e.consume()
                    }
                },
            )
            installContextKeys(
                this,
                focusedBounds = { focusedTarget()?.let(::targetBounds) },
                showMenu = { at -> focusedTarget()?.let { showMenu(it, at, null) } },
                showPicker = { at -> focusedTarget()?.let { showPicker(it, at) } },
            )
        }

        private fun showMenu(
            target: Target,
            at: RelativePoint,
            location: ReviewCodeLocation?,
        ) {
            val project = project ?: return
            val group = DefaultActionGroup()
            val hasText =
                when (target) {
                    is Target.File -> availableText(target.file) != null
                    is Target.Block -> files.firstOrNull { it.absolutePath == target.block.absolutePath }?.let(::availableText) != null
                }
            if (hasText) {
                group.add(
                    object : DumbAwareAction(InsightBundle.message("action.Insight.PickContext.text")) {
                        override fun actionPerformed(e: AnActionEvent) = showPicker(target, at)
                    },
                )
            }
            val first =
                when (target) {
                    is Target.File -> target.file.blocks.firstOrNull()
                    is Target.Block -> target.block
                }
            if (first != null) {
                val name = (target as? Target.File)?.file?.filePath?.substringAfterLast('/')
                group.add(
                    object : DumbAwareAction(name?.let { "Open $it" } ?: "Open block in editor") {
                        override fun actionPerformed(e: AnActionEvent) = openBlock(first)
                    },
                )
            }
            if (target is Target.Block && onChat != null) {
                group.add(
                    object : DumbAwareAction(
                        "Chat about this block",
                        "Open a chat about this block with its score and code in context",
                        AllIcons.Toolwindows.ToolWindowMessages,
                    ) {
                        override fun actionPerformed(e: AnActionEvent) = onChat.invoke(target.block)
                    },
                )
            }
            if (target is Target.Block && onUseAsReference != null) {
                group.add(
                    object : DumbAwareAction("Use as match reference") {
                        override fun actionPerformed(e: AnActionEvent) = onUseAsReference.invoke(target.block)
                    },
                )
            }
            if (location != null) {
                group.addSeparator()
                group.addAll(ReviewCodeNavigation.actions(project) { location })
            }
            ActionManager
                .getInstance()
                .createActionPopupMenu("InsightHeatmap", group)
                .component
                .show(at.component, at.originalPoint.x, at.originalPoint.y)
        }

        /** Shown source text of [file] without re-reading disk on the EDT; null if the file is unavailable. */
        private fun availableText(file: HeatFile): String? {
            views[file.absolutePath to file.fingerprint]?.let { return if (it.available) it.view.text else null }
            return try {
                file.text
            } catch (_: IllegalStateException) {
                null
            }
        }

        /** Opens the picker for a whole file, or for a block's lines as a selection labelled by its name and kind. */
        private fun showPicker(
            target: Target,
            at: RelativePoint,
        ) {
            val project = project ?: return
            when (target) {
                is Target.File -> {
                    val file = target.file
                    val text = availableText(file) ?: return
                    val data =
                        ReviewCodeNavigation.reviewContext(
                            this,
                            ReviewCodeLocation(file.filePath, text, 1, 0, file.absolutePath),
                        )
                    prepareContextPicker(project, this, at) {
                        capturedSourcePick(project, ContextOrigin.OTHER, file.filePath, file.absolutePath, text, null, data)
                    }
                }
                is Target.Block -> {
                    val block = target.block
                    val text = files.firstOrNull { it.absolutePath == block.absolutePath }?.let(::availableText) ?: return
                    val location = ReviewCodeLocation(block.filePath, text, block.lines.first, 0, block.absolutePath)
                    val data = ReviewCodeNavigation.reviewContext(this, location)
                    val label = heatBlockPickLabel(block.name, block.kind?.unit, block.lines)
                    prepareContextPicker(project, this, at) {
                        val pick =
                            ReviewCodeNavigation.buildContextPick(project, location, data, block.lines) ?: return@prepareContextPicker null
                        ContextPick(
                            pick.origin,
                            pick.candidates.map {
                                if (it.kind == ContextScopeKind.SELECTION && it.lines == block.lines) it.copy(label = label) else it
                            },
                            pick.data,
                            pick.defaultIndex,
                        )
                    }
                }
            }
        }

        /** Shows [files], keeping the camera where it is. Views are reused for unchanged files, so highlighting carries over. */
        fun setFiles(files: List<HeatFile>) {
            closeBoardSearch()
            this.files = files
            chatButtons.clear()
            val pad = JBUI.scale(PAD)
            val wanted = files.map { it.absolutePath to it.fingerprint }.toSet()
            views.keys.retainAll(wanted)
            val sized =
                files.map { file ->
                    // Taken even when the view is reused, so the file does not keep its text.
                    val extracted = file.takeExtractedText()
                    views
                        .getOrPut(file.absolutePath to file.fingerprint) {
                            var available = true
                            val text =
                                try {
                                    extracted ?: file.text
                                } catch (e: IllegalStateException) {
                                    available = false
                                    e.message
                                }
                            val view =
                                SourceTextView(text, 0, 1.0).apply {
                                    onChange = ::repaint
                                    if (available) syntaxHighlights?.attach(file.filePath, this)
                                }
                            FileView(view, available)
                        }.also { it.view.size = it.view.preferredSize }
                }
            // One outlier line must not set the width of every file: the column fits nearly all lines, up to a cap, and wider files scroll.
            val fitted =
                sized.maxOfOrNull {
                    val view = it.view
                    minOf(view.width, view.widthForColumns(view.columnsAtPercentile(FIT_PERCENTILE)))
                } ?: 0
            val cap = sized.maxOfOrNull { it.view.widthForColumns(MAX_COLUMNS) } ?: 0
            val codeWidth = minOf(fitted, cap) + 2
            scrolls.keys.retainAll(files.map { it.absolutePath }.toSet())
            var y = pad
            laid =
                files.zip(sized).map { (file, sizedView) ->
                    val view = sizedView.view
                    val section = Rectangle(pad, y, codeWidth, headerHeight + view.height + 2)
                    y += section.height + JBUI.scale(SECTION_GAP)
                    Laid(file, view, sizedView.available, section, section.y + 1 + headerHeight).also {
                        it.scroll = (scrolls[file.absolutePath] ?: 0).coerceIn(0, it.overflow)
                    }
                }
            railX = pad + codeWidth + JBUI.scale(GAP)
            val chatGutter = if (onChat != null) JBUI.scale(CHAT_GUTTER) else 0
            documentSize = Dimension(railX + railWidth + chatGutter + pad, if (laid.isEmpty()) 0 else y - JBUI.scale(SECTION_GAP) + pad)
            hovered = null
            applyScores(heat)
            contentChanged()
        }

        /** Shows [scores] without changing the layout: tints, gutter marks, rail bars and file headers. */
        fun applyScores(scores: HeatScores) {
            heat = scores
            for (item in laid) {
                item.view.marks = item.blocks.map { SourceTextView.LineBand(it.lines, markColor(it)) }
                item.view.bands = bandsOf(item)
            }
            repaint()
        }

        private fun bandsOf(item: Laid): List<SourceTextView.LineBand> =
            item.blocks.mapNotNull { block ->
                val score = heat.scores[block.id]
                when {
                    block === hovered -> SourceTextView.LineBand(block.lines, HOVER)
                    block.key == heat.current -> SourceTextView.LineBand(block.lines, CURRENT)
                    score != null && score >= heat.threshold -> SourceTextView.LineBand(block.lines, heatColor(score, BAND_ALPHA))
                    else -> null
                }
            }

        /** Re-tints only the files of the blocks hovered before and now; scores and gutter marks are unchanged by a hover. */
        private fun applyHover(block: HeatBlock?) {
            val previous = hovered
            hovered = block
            for (path in setOfNotNull(previous?.absolutePath, block?.absolutePath)) {
                laid.firstOrNull { it.file.absolutePath == path }?.let { it.view.bands = bandsOf(it) }
            }
            repaint()
        }

        /** The laid file whose section holds document row [y]; sections are laid top to bottom without overlap. */
        private fun laidAt(y: Double): Laid? = laid.sectionAt(y) { it.section }

        /** The code of [block] in document pixels, across its file's code column and its lines. */
        fun blockBounds(block: HeatBlock): Rectangle? {
            val item = laid.firstOrNull { it.file.absolutePath == block.absolutePath && it.available } ?: return null
            return Rectangle(item.section.x, item.blockTop(block), item.section.width, item.blockBottom(block) - item.blockTop(block))
        }

        fun fileOf(block: HeatBlock): Int = files.indexOfFirst { it.absolutePath == block.absolutePath }

        /** Brings [block] into view at a readable zoom and outlines it; [anchor] is the click that asked for it, if any. */
        fun focus(
            block: HeatBlock,
            anchor: Point2D? = null,
        ) {
            val bounds = blockBounds(block) ?: return
            selected?.invoke(block)
            focusOn(bounds, anchor)
        }

        /**
         * The file at [absolutePath] in document pixels: its [lines] (clamped to the file), else its header and first lines;
         * null when the file isn't shown.
         */
        fun fileBounds(
            absolutePath: String,
            lines: IntRange? = null,
        ): Rectangle? {
            val item = laid.firstOrNull { it.file.absolutePath == absolutePath } ?: return null
            val count = item.view.lineCount
            if (lines == null || count == 0) {
                val height = headerHeight + minOf(item.view.height, item.view.rowHeight * REVEAL_FILE_LINES) + 1
                return Rectangle(item.section.x, item.section.y, item.section.width, height)
            }
            val first = lines.first.coerceIn(1, count)
            val last = lines.last.coerceIn(first, count)
            val top = item.lineTop(first)
            return Rectangle(item.section.x, top, item.section.width, item.lineTop(last) + item.view.rowHeight - top)
        }

        /** Scrolls to [lines] of the file at [absolutePath], or to its top, once the panel has a size; false when the file isn't shown. */
        fun reveal(
            absolutePath: String,
            lines: IntRange? = null,
        ): Boolean {
            val bounds = fileBounds(absolutePath, lines) ?: return false
            if (width <= 0 || height <= 0) {
                pendingReveal = bounds
            } else {
                pendingReveal = null
                focusOn(bounds, null)
            }
            return true
        }

        fun boardControls(): JPanel =
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                border = JBUI.Borders.empty(2, 8)
                add(findButton, BorderLayout.WEST)
                add(controls(), BorderLayout.EAST)
            }

        fun openBoardSearch() {
            if (!findButton.isShowing || files.isEmpty() || boardSearch != null) return
            val snapshot = files
            val popup =
                showSearchPopup(
                    findButton,
                    SearchPopupText(
                        title = InsightBundle.message("heat.board.find.title"),
                        placeholder = InsightBundle.message("heat.board.find.placeholder"),
                        resultsLabel = InsightBundle.message("heat.board.find.results"),
                        noResults = InsightBundle.message("heat.board.find.empty"),
                        tooltip = InsightBundle.message("heat.board.find.keys"),
                        searching = InsightBundle.message("heat.board.find.searching"),
                    ),
                    listHeight = 216,
                    find = { query ->
                        withContext(Dispatchers.Default) {
                            searchHeatBoard(snapshot, query).map { hit ->
                                val path = hit.file.filePath
                                val folder = path.substringBeforeLast('/', "")
                                val location = hit.line?.let { "${path.substringAfterLast('/')}:$it" }.orEmpty()
                                val detail = listOf(location, folder).filter { it.isNotEmpty() }.joinToString(" · ")
                                SearchPopupItem(hit, hit.name, detail)
                            }
                        }
                    },
                ) { hit ->
                    if (isShowing && files === snapshot) {
                        revealSearchHit(hit)
                        SwingUtilities.invokeLater { if (isShowing) requestFocusInWindow() }
                    }
                }
            boardSearch = popup
            Disposer.register(popup) { boardSearch = null }
        }

        fun closeBoardSearch() {
            boardSearch?.cancel()
        }

        private fun revealSearchHit(hit: HeatBoardHit) {
            val line = hit.line
            val column = hit.column
            if (line == null || column == null) {
                reveal(hit.file.absolutePath, line?.let { it..it })
                return
            }
            val item = laid.firstOrNull { it.file === hit.file } ?: return
            val x = item.view.xAtColumn(line, column)
            if (x !in item.scroll until item.scroll + item.viewport) scrollTo(item, x - item.viewport / 3)
            val left = (x - item.scroll - JBUI.scale(16)).coerceIn(0, item.viewport - 1)
            focusOn(
                Rectangle(item.section.x + 1 + left, item.lineTop(line), minOf(JBUI.scale(120), item.viewport - left), item.view.rowHeight),
                null,
            )
        }

        override fun dispose() {
            closeBoardSearch()
            super.dispose()
        }

        override fun stickyInset(zoom: Double): Double = headerHeight * headerScale(zoom)

        private fun headerScale(zoom: Double) = maxOf(zoom, HEADER_MIN_SCALE)

        // Hit testing

        private fun headerAt(screen: Point2D): HeatFile? = headerAreas.firstOrNull { it.first.contains(screen) }?.second

        private fun chatButtonAt(screen: Point2D): HeatBlock? = chatButtons.firstOrNull { it.first.contains(screen) }?.second

        internal fun chatButtonBounds(block: HeatBlock): Rectangle2D? = chatButtons.firstOrNull { it.second === block }?.first

        private fun blockAt(document: Point2D): HeatBlock? {
            val item = laidAt(document.y)?.takeIf { it.available } ?: return null
            val inCode = document.x >= item.section.x && document.x < item.section.x + item.section.width
            // The chat button sits right of the rail; its zone belongs to the block so the pointer can reach it without losing the hover.
            val chatReach = if (onChat != null) JBUI.scale(CHAT_BUTTON_GAP + CHAT_BUTTON_SIZE) / camera.zoom else 0.0
            val inRail = document.x >= railX && document.x < railX + railWidth + chatReach
            if (!inCode && !inRail) return null
            val line = item.view.lineAt((document.y - item.codeTop).toInt()) ?: return null
            return item.file.blockAt(line)
        }

        internal fun locationAt(screen: Point): ReviewCodeLocation? {
            if (headerAt(screen) != null) return null
            val document = camera.toDocument(screen)
            val item = laidAt(document.y)?.takeIf { document.y >= it.codeTop } ?: return null
            val row = item.view.lineAt((document.y - item.codeTop).toInt()) ?: return null
            val column = item.view.columnAt(row, (document.x - item.section.x - 1).toInt() + item.scroll) ?: return null
            val text = availableText(item.file) ?: return null
            return ReviewCodeLocation(item.file.filePath, text, row, column, item.file.absolutePath, SourceSide.CURRENT, null)
        }

        override fun hover(
            document: Point2D.Double?,
            screen: Point?,
        ) {
            val link = screen?.let { point -> links.any { it.first.contains(point) } } == true
            val chatHover = if (screen == null || headerAt(screen) != null) null else chatButtonAt(screen)
            val block = if (screen == null || document == null || headerAt(screen) != null) null else (chatHover ?: blockAt(document))
            cursor = if (link || block != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
            if (block === hovered) return
            applyHover(block)
        }

        override fun click(
            document: Point2D.Double,
            screen: Point,
        ) {
            links.firstOrNull { it.first.contains(screen) }?.let { (_, file) ->
                file.blocks.firstOrNull()?.let(openBlock)
                return
            }
            if (headerAt(screen) != null) return
            chatButtonAt(screen)?.let { block ->
                selected?.invoke(block)
                onChat?.invoke(block)
                return
            }
            blockAt(document)?.let { focus(it, screen) }
        }

        override fun getToolTipText(event: MouseEvent): String? {
            headerAt(event.point)?.let { return if (links.any { it.first.contains(event.point) }) "Open ${it.filePath}" else it.filePath }
            chatButtonAt(event.point)?.let { return "Chat about ${it.name}" }
            return blockAt(camera.toDocument(event.point))?.let(::describe)
        }

        // Painting

        override fun paintDocument(
            g: Graphics2D,
            visible: Rectangle2D,
            zoom: Double,
        ) {
            val simplified =
                laid
                    .firstOrNull()
                    ?.view
                    ?.rowHeight
                    ?.let { it * zoom < JBUI.scale(MIN_READABLE_ROW) } ?: false
            for (item in laid) {
                val section = item.section
                if (section.y > visible.maxY || section.y + section.height < visible.y) continue
                g.color = UIUtil.getListBackground()
                g.fill(section)
                g.color = UIUtil.getPanelBackground()
                g.fillRect(section.x, section.y, section.width, headerHeight + 1)
                val view = item.view
                view.simplified = simplified
                val code = g.create() as Graphics2D
                try {
                    code.clip(Rectangle(section.x + 1, item.codeTop, item.viewport, view.height))
                    code.translate(section.x + 1 - item.scroll, item.codeTop)
                    view.paintTo(code)
                } finally {
                    code.dispose()
                }
                g.color = JBColor.border()
                g.stroke = hairline(zoom)
                g.draw(Rectangle2D.Double(section.x.toDouble(), section.y.toDouble(), section.width.toDouble(), section.height.toDouble()))
                paintRail(g, item, zoom)
            }
        }

        private fun scoreX(score: Double) = railX + RAIL_INSET * railWidth + (1 - 2 * RAIL_INSET) * railWidth * score

        private fun paintRail(
            g: Graphics2D,
            item: Laid,
            zoom: Double,
        ) {
            if (!item.available) return
            val view = item.view
            val top = item.lineTop(1).toDouble()
            val bottom = item.lineTop(view.lineCount.coerceAtLeast(1)) + view.rowHeight.toDouble()
            val axisStart = scoreX(0.0)
            val axisEnd = scoreX(1.0)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = JBColor.border()
            g.stroke = hairline(zoom)
            g.draw(Line2D.Double(axisStart, top, axisStart, bottom))
            val thresholdX = scoreX(heat.threshold)
            val dash = (3 / zoom).toFloat()
            g.stroke = BasicStroke((1 / zoom).toFloat(), BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(dash, dash), 0f)
            g.draw(Line2D.Double(thresholdX, top, thresholdX, bottom))
            g.stroke = hairline(zoom)
            val gap = 1 / zoom
            for (block in item.blocks) {
                val y = item.blockTop(block) + gap
                val height = (item.blockBottom(block) - item.blockTop(block) - 2 * gap).coerceAtLeast(gap)
                val score = heat.scores[block.id]
                val whole = Rectangle2D.Double(axisStart, y, axisEnd - axisStart, height)
                when {
                    score == null -> {
                        g.color = if (block.id in heat.failures) JBColor.RED else JBColor.border()
                        g.draw(whole)
                    }
                    else -> {
                        g.color = heatColor(score, if (score >= heat.threshold) 230 else 90)
                        g.fill(Rectangle2D.Double(axisStart, y, (scoreX(score) - axisStart).coerceAtLeast(2 / zoom), height))
                    }
                }
                if (block === hovered || block.key == heat.current) {
                    g.color = JBUI.CurrentTheme.Focus.focusColor()
                    g.draw(whole)
                }
            }
        }

        override fun paintScreen(g: Graphics2D) {
            UISettings.setupAntialiasing(g)
            links.clear()
            headerAreas.clear()
            chatButtons.clear()
            scrollbars.clear()
            val zoom = camera.zoom
            val scale = headerScale(zoom)
            val label = factsFont.deriveFont((factsFont.size2D * minOf(scale, 1.4)).toFloat())
            val labelMetrics = g.getFontMetrics(label)
            for (item in laid) {
                val section = camera.toScreen(item.section)
                if (section.y > height || section.maxY < 0) continue
                paintBarLabels(g, item, label)
                if (onChat != null) paintChatButtons(g, item)
                paintHeader(g, item, section, scale)
                paintScrollbar(g, item, section, scale)
            }
            // Rulers go last so a sticky header never covers its rail's scale.
            for (item in laid) {
                val section = camera.toScreen(item.section)
                if (section.y > height || section.maxY < 0) continue
                paintRuler(g, section, scale, label, labelMetrics)
            }
        }

        /** A file's horizontal scrollbar, stuck to the bottom of the visible part of its section, only when its code runs wider. */
        private fun paintScrollbar(
            g: Graphics2D,
            item: Laid,
            section: Rectangle2D,
            scale: Double,
        ) {
            if (item.overflow <= 0) return
            val thickness = JBUI.scale(SCROLLBAR_HEIGHT).toDouble()
            val bottom = minOf(section.maxY, height.toDouble()) - 1
            if (bottom - thickness < section.y + headerHeight * scale) return
            val track = Rectangle2D.Double(section.x + 1, bottom - thickness, section.width - 2, thickness)
            val (offset, length) = scrollThumb(track.width, item.viewport, item.view.width, item.scroll, JBUI.scale(MIN_THUMB).toDouble())
            val thumb = Rectangle2D.Double(track.x + offset, track.y, length, thickness)
            val bar = Scrollbar(item, track, thumb)
            scrollbars += bar
            g.color = SCROLL_TRACK
            g.fill(track)
            g.color = if (bar.item === grabbed?.item) SCROLL_THUMB_ACTIVE else SCROLL_THUMB
            g.fill(Rectangle2D.Double(thumb.x, thumb.y + 1, thumb.width, thumb.height - 2))
        }

        private fun scrollTo(
            item: Laid,
            value: Int,
        ) {
            val next = value.coerceIn(0, item.overflow)
            if (next == item.scroll) return
            item.scroll = next
            scrolls[item.file.absolutePath] = next
            repaint()
        }

        private fun dragThumb(screen: Point) {
            val bar = grabbed ?: return
            val scroll = thumbScroll(screen.x - grabOffset, bar.track, bar.thumb.width, bar.item.overflow) ?: return
            scrollTo(bar.item, scroll)
        }

        override fun press(screen: Point): Boolean {
            val bar = scrollbars.firstOrNull { it.track.contains(screen) } ?: return false
            grabbed = bar
            // Pressing the track outside the thumb centers the thumb on the pointer.
            grabOffset = if (bar.thumb.contains(screen)) screen.x - bar.thumb.x else bar.thumb.width / 2
            dragThumb(screen)
            repaint()
            return true
        }

        override fun drag(screen: Point) = dragThumb(screen)

        override fun release() {
            grabbed = null
            repaint()
        }

        override fun scrollAt(
            screen: Point,
            amount: Double,
        ): Boolean {
            val item = laid.firstOrNull { it.overflow > 0 && camera.toScreen(it.section).contains(screen) } ?: return false
            scrollTo(item, item.scroll + (amount / camera.zoom).roundToInt())
            return true
        }

        private fun headerTop(
            section: Rectangle2D,
            headerHeight: Double,
        ) = section.y.coerceAtLeast(0.0).coerceAtMost(section.maxY - headerHeight)

        private fun paintHeader(
            g: Graphics2D,
            item: Laid,
            section: Rectangle2D,
            scale: Double,
        ) {
            val height = headerHeight * scale
            val top = headerTop(section, height)
            val area = Rectangle2D.Double(section.x, top, section.width, height)
            headerAreas += area to item.file
            val clip = g.clip
            g.clip(area)
            g.color = UIUtil.getPanelBackground()
            g.fill(area)
            g.color = JBColor.border()
            g.draw(Rectangle2D.Double(area.x, area.y, area.width - 1, area.height - 1))
            val inset = JBUI.scale(8) * scale
            var x = area.x + inset
            val name = item.file.filePath.substringAfterLast('/')
            val icon = FileTypeManager.getInstance().getFileTypeByFileName(name).icon ?: AllIcons.FileTypes.Any_type
            val centerY = area.y + area.height / 2
            icon.paintIcon(this, g, x.roundToInt(), (centerY - icon.iconHeight / 2.0).roundToInt())
            x += icon.iconWidth + JBUI.scale(6) * scale
            val nameFont = headerFont.deriveFont((headerFont.size2D * scale).toFloat())
            val nameMetrics = g.getFontMetrics(nameFont)
            val nameBaseline = (centerY + (nameMetrics.ascent - nameMetrics.descent) / 2.0).toFloat()
            g.font = nameFont
            g.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
            g.drawString(name, x.toFloat(), nameBaseline)
            val nameWidth = nameMetrics.stringWidth(name)
            links += Rectangle2D.Double(x, area.y, nameWidth.toDouble(), area.height).createIntersection(area) to item.file
            x += nameWidth + JBUI.scale(8) * scale
            // The folder and facts are secondary: smaller and muted beside the name.
            val small = factsFont.deriveFont((factsFont.size2D * scale).toFloat())
            val smallMetrics = g.getFontMetrics(small)
            val baseline = (centerY + (smallMetrics.ascent - smallMetrics.descent) / 2.0).toFloat()
            val details =
                listOfNotNull(
                    item.file.filePath
                        .substringBeforeLast('/', "")
                        .takeIf { it.isNotEmpty() },
                    fileFacts(item.file),
                ).joinToString(" · ")
            g.font = small
            g.color = UIUtil.getContextHelpForeground()
            g.drawString(details, x.toFloat(), baseline)
            g.clip = clip
        }

        private fun paintRuler(
            g: Graphics2D,
            section: Rectangle2D,
            scale: Double,
            font: Font,
            metrics: java.awt.FontMetrics,
        ) {
            val height = headerHeight * scale
            val top = headerTop(section, height)
            val left = (railX - camera.x) * camera.zoom
            val width = railWidth * camera.zoom
            val area = Rectangle2D.Double(left, top, width, height)
            g.color = UIUtil.getPanelBackground()
            g.fill(area)
            val tickHeight = JBUI.scale(4).toDouble()
            val bottom = area.maxY - 1
            val start = (scoreX(0.0) - camera.x) * camera.zoom
            val end = (scoreX(1.0) - camera.x) * camera.zoom
            g.color = JBColor.border()
            g.draw(Line2D.Double(start, bottom, end, bottom))
            val labelWidth = metrics.stringWidth(percent(1.0)) + JBUI.scale(4)
            val labelStride = heatLabelStride(TICK_COUNT, end - start, labelWidth)
            g.font = font
            for (tick in 0 until TICK_COUNT) {
                val fraction = tick.toDouble() / (TICK_COUNT - 1)
                val x = start + (end - start) * fraction
                g.color = JBColor.border()
                g.draw(Line2D.Double(x, bottom - tickHeight, x, bottom))
                val labelled = labelStride != null && tick % labelStride == 0
                if (labelled) {
                    val text = percent(fraction)
                    g.color = UIUtil.getContextHelpForeground()
                    g.drawString(
                        text,
                        (x - metrics.stringWidth(text) / 2.0).toFloat(),
                        (bottom - tickHeight - metrics.descent - 1).toFloat(),
                    )
                }
            }
        }

        /** Each scored bar's percentage, in screen pixels, wherever the bar is tall enough to hold it. */
        private fun paintBarLabels(
            g: Graphics2D,
            item: Laid,
            font: Font,
        ) {
            g.font = font
            val metrics = g.fontMetrics
            val zoom = camera.zoom
            val axisStart = (scoreX(0.0) - camera.x) * zoom
            val axisEnd = (scoreX(1.0) - camera.x) * zoom
            val pad = JBUI.scale(4)
            for (block in item.blocks) {
                val score = heat.scores[block.id] ?: continue
                val top = (item.blockTop(block) - camera.y) * zoom
                val height = (item.blockBottom(block) - item.blockTop(block)) * zoom
                if (height < metrics.ascent || top > this.height || top + height < 0) continue
                val text = percent(score)
                val textWidth = metrics.stringWidth(text)
                val barEnd = (scoreX(score) - camera.x) * zoom
                val (x, inside) = heatBarLabelX(axisStart, axisEnd, barEnd, textWidth, pad) ?: continue
                g.color = if (inside && score >= heat.threshold) Color.WHITE else UIUtil.getContextHelpForeground()
                g.drawString(text, x.toFloat(), (top + minOf(height, metrics.height.toDouble()) - metrics.descent).toFloat())
            }
        }

        /** Inline chat buttons beside histogram bars for hovered, selected, active, or previously chatted blocks. */
        private fun paintChatButtons(
            g: Graphics2D,
            item: Laid,
        ) {
            val zoom = camera.zoom
            val side = JBUI.scale(CHAT_BUTTON_SIZE).toDouble()
            val x = (railX + railWidth - camera.x) * zoom + JBUI.scale(CHAT_BUTTON_GAP)
            val icon = AllIcons.Toolwindows.ToolWindowMessages
            val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
            val arc = JBUI.scale(6).toDouble()
            for (block in item.blocks) {
                val active = block.key == heat.activeChat
                val chatted = block.key in heat.chatted
                val isHovered = block === hovered
                val isCurrent = block.key == heat.current
                if (!isHovered && !isCurrent && !active && !chatted) continue
                val top = (item.blockTop(block) - camera.y) * zoom
                val barHeight = (item.blockBottom(block) - item.blockTop(block)) * zoom
                if (top > this.height || top + barHeight < 0) continue
                val y =
                    if (barHeight >= side) {
                        top + (barHeight - side) / 2.0
                    } else {
                        top + (barHeight - side) / 2.0
                    }.coerceIn(top, maxOf(top, top + barHeight - side))
                val rect = Rectangle2D.Double(x, y, side, side)
                chatButtons += rect to block
                if (active || isHovered) {
                    g.color = if (active) ColorUtil.withAlpha(link, 0.18) else JBUI.CurrentTheme.ActionButton.hoverBackground()
                    g.fill(
                        java.awt.geom.RoundRectangle2D
                            .Double(rect.x, rect.y, rect.width, rect.height, arc, arc),
                    )
                    if (active) {
                        g.color = ColorUtil.withAlpha(link, 0.7)
                        g.draw(
                            java.awt.geom.RoundRectangle2D
                                .Double(rect.x, rect.y, rect.width - 1, rect.height - 1, arc, arc),
                        )
                    }
                }
                val iconX = (rect.x + (side - icon.iconWidth) / 2.0).roundToInt()
                val iconY = (rect.y + (side - icon.iconHeight) / 2.0).roundToInt()
                icon.paintIcon(this, g, iconX, iconY)
                if (chatted && !active) {
                    val dot = JBUI.scale(6).toDouble()
                    g.color = link
                    g.fill(
                        java.awt.geom.Ellipse2D
                            .Double(rect.maxX - dot, rect.y, dot, dot),
                    )
                }
            }
        }

        private fun fileFacts(file: HeatFile): String =
            heatFileFacts(file.blocks.size, file.blocks.mapNotNull { heat.scores[it.id] }, heat.threshold)

        private fun describe(block: HeatBlock): String =
            heatBlockDescription(block.name, block.lines, heat.scores[block.id], heat.failures[block.id])

        private fun markColor(block: HeatBlock): Color =
            heat.scores[block.id]?.let { heatColor(it, 255) }
                ?: if (block.id in heat.failures) JBColor.RED else JBColor.border()

        companion object {
            private const val PAD = 12
            private const val REVEAL_FILE_LINES = 12
            private const val GAP = 10
            private const val SECTION_GAP = 18
            private const val RAIL_WIDTH = 150
            private const val CHAT_GUTTER = 24
            private const val CHAT_BUTTON_SIZE = 20
            private const val CHAT_BUTTON_GAP = 4
            private const val RAIL_INSET = 0.08
            private const val TICK_COUNT = 5
            private const val BAND_ALPHA = 110

            /** The code column fits this share of the lines, so a few very long ones scroll instead of widening every file. */
            private const val FIT_PERCENTILE = 0.95

            /** The code column never grows beyond this many characters; wider lines scroll. */
            private const val MAX_COLUMNS = 140
            private const val SCROLLBAR_HEIGHT = 8
            private const val MIN_THUMB = 24
            private val SCROLL_TRACK = JBColor(Color(0, 0, 0, 20), Color(255, 255, 255, 24))
            private val SCROLL_THUMB = JBColor(Color(0, 0, 0, 90), Color(255, 255, 255, 100))
            private val SCROLL_THUMB_ACTIVE = JBColor(Color(0, 0, 0, 150), Color(255, 255, 255, 160))

            /** Headers and labels shrink with the document only down to this scale, so they stay readable in an overview. */
            private const val HEADER_MIN_SCALE = 0.85

            /** Below this many screen pixels per line, code is drawn as bars instead of unreadable text. */
            private const val MIN_READABLE_ROW = 6
            private val HOVER = JBColor(Color(0x40, 0x80, 0xff, 48), Color(0x58, 0x9d, 0xf6, 56))
            private val CURRENT = JBColor(Color(0x40, 0x80, 0xff, 72), Color(0x58, 0x9d, 0xf6, 80))
            private val COLD = Color(0xf2, 0xc9, 0x4c)
            private val HOT = Color(0xe0, 0x3a, 0x2f)

            /** Yellow for a weak match through red for a strong one, at [alpha]. */
            internal fun heatColor(
                score: Double,
                alpha: Int,
            ): Color {
                val t = score.coerceIn(0.0, 1.0)

                fun mix(
                    a: Int,
                    b: Int,
                ) = (a + (b - a) * t).roundToInt()
                return Color(mix(COLD.red, HOT.red), mix(COLD.green, HOT.green), mix(COLD.blue, HOT.blue), alpha)
            }

            internal fun percent(value: Double) = heatPercent(value)
        }
    }

/**
 * A horizontal scrollbar thumb on a track of [track] pixels for a [viewport] over [content] scrolled by [scroll]: its offset
 * and length, at least [minThumb] long. The thumb fills the track when everything fits.
 */
internal fun scrollThumb(
    track: Double,
    viewport: Int,
    content: Int,
    scroll: Int,
    minThumb: Double,
): Pair<Double, Double> {
    if (content <= viewport || content <= 0) return 0.0 to track
    val length = (track * viewport / content).coerceIn(minOf(minThumb, track), track)
    val travel = (content - viewport).toDouble()
    return (track - length) * (scroll / travel).coerceIn(0.0, 1.0) to length
}

/**
 * The scroll, from 0 to [overflow], of a scrollbar whose thumb of [thumbWidth] starts at [thumbX] on [track]; null when the
 * thumb fills the track and cannot move.
 */
internal fun thumbScroll(
    thumbX: Double,
    track: Rectangle2D,
    thumbWidth: Double,
    overflow: Int,
): Int? {
    val room = track.width - thumbWidth
    if (room <= 0) return null
    return (((thumbX - track.x) / room).coerceIn(0.0, 1.0) * overflow).roundToInt()
}
