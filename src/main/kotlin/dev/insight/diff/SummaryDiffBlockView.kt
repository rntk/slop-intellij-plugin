package dev.insight.diff

import com.intellij.ide.ui.UISettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.project.Project
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.core.runCatchingReported
import dev.insight.model.ReviewFile
import dev.insight.review.WallBlock
import dev.insight.review.WallLine
import dev.insight.review.wall.WallSpan
import dev.insight.review.wall.WallSyntax
import dev.insight.review.wall.wallLoadMoreLines
import dev.insight.review.wall.wallRowSpans
import dev.insight.review.wall.wallSegments
import dev.insight.review.wall.wallSideExtents
import dev.insight.review.wall.wallSkimBlock
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.installContextKeys
import dev.insight.ui.uiCoroutineScope
import dev.insight.ui.zoomScaled
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.AWTKeyStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.lang.ref.WeakReference
import javax.swing.AbstractAction
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Full-height, viewport-clipped unified diff view for a single [ReviewFile] inside the Summaries Diff mode.
 * Mirrors the wall's Skim blocks so readers scroll a single outer pane without nested scrollbars inside diffs.
 */
internal class SummaryDiffBlockView(
    val file: ReviewFile,
    private val zoom: Double,
    private val requestHighlight: ((SummaryDiffBlockView) -> Unit)? = null,
    /** Opens the Context picker for a row of the block (null for the whole file) at a point of this view; null offers none. */
    private val onContext: ((WallLine?, RelativePoint) -> Unit)? = null,
    private val onDoubleClickLine: ((ReviewFile, WallLine?) -> Unit)? = null,
) : AccessibleCanvas() {
    internal var block: WallBlock = wallSkimBlock(wallBlock(file))
        private set

    internal var rowSpans: List<List<WallSpan>?>? = null
        set(value) {
            if (field !== value) {
                field = value
                repaint()
            }
        }

    private var highlightRequested = false
    private var styled: Pair<Font, MutableMap<Int, Font>>? = null

    init {
        isOpaque = true
        isFocusable = true
        setFocusTraversalKeys(
            KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS,
            setOf(AWTKeyStroke.getAWTKeyStroke(KeyEvent.VK_TAB, InputEvent.CTRL_DOWN_MASK)),
        )
        setFocusTraversalKeys(
            KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS,
            setOf(AWTKeyStroke.getAWTKeyStroke(KeyEvent.VK_TAB, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK)),
        )
        updateAccessibility()
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = repaint()

                override fun focusLost(e: FocusEvent) = repaint()
            },
        )
        bindKey(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "summary-diff-block-open") {
            onDoubleClickLine?.invoke(file, null)
        }
        val expandAction = {
            if (canLoadMore()) {
                loadMoreLines()
            }
        }
        bindKey(KeyStroke.getKeyStroke('l'), "summary-diff-block-load-more-lower", expandAction)
        bindKey(KeyStroke.getKeyStroke('L'), "summary-diff-block-load-more-upper", expandAction)
        bindKey(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK), "summary-diff-block-load-more-enter", expandAction)
        val mouse =
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) requestFocusInWindow()
                    showContextAt(e)
                }

                override fun mouseReleased(e: MouseEvent) = showContextAt(e)

                override fun mouseClicked(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    if (e.clickCount == 1 && isFooterAt(e.y)) {
                        loadMoreLines()
                    } else if (e.clickCount == 2 && !isFooterAt(e.y)) {
                        onDoubleClickLine?.invoke(file, lineAt(e.y))
                    }
                }

                override fun mouseMoved(e: MouseEvent) {
                    val target = if (isFooterAt(e.y)) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR
                    if (cursor.type != target) cursor = Cursor.getPredefinedCursor(target)
                }

                override fun mouseExited(e: MouseEvent) {
                    if (cursor.type != Cursor.DEFAULT_CURSOR) cursor = Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
                }
            }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        if (onContext != null) {
            // The block has no row cursor, so keys open the file's context at the top of what is in view.
            val anchor = {
                RelativePoint(
                    this,
                    visibleRect.let { Point(it.x + minOf(it.width, 24), it.y + minOf(it.height, JBUI.scale(24))) },
                )
            }
            installContextKeys(this, showMenu = { onContext(null, anchor()) }, showPicker = { onContext(null, anchor()) })
        }
    }

    private fun resolveScheme(): EditorColorsScheme? =
        if (ApplicationManager.getApplication() != null) EditorColorsManager.getInstance()?.globalScheme else null

    private fun resolveTextFont(scheme: EditorColorsScheme?): Font {
        val base = scheme?.getFont(EditorFontType.PLAIN) ?: JBFont.regular()
        return base.deriveFont(base.size2D * zoom.toFloat())
    }

    private fun measure(): Metrics {
        val scheme = resolveScheme()
        val textFont = resolveTextFont(scheme)
        val fm = getFontMetrics(textFont)
        val lineHeight = fm.height.coerceAtLeast(1)
        val pad = zoomScaled(PADDING, zoom)
        val charWidth = fm.charWidth('M').coerceAtLeast(1)
        return Metrics(scheme, textFont, fm, lineHeight, pad, charWidth)
    }

    private fun footerText(): String? =
        when {
            block.lines.isEmpty() -> EMPTY_BLOCK_TEXT
            block.hiddenLines > 0 ->
                "⋯ ${block.hiddenLines} more ${if (block.hiddenLines == 1) "line" else "lines"}; click to load remaining lines"
            else -> null
        }

    override fun getPreferredSize(): Dimension {
        val m = measure()
        val footer = footerText()
        val totalRows = block.lines.size + if (footer != null) 1 else 0
        val maxChars = maxOf(block.lines.maxOfOrNull { it.text.length } ?: 0, footer?.length ?: 0)
        return Dimension(m.pad * 2 + maxChars * m.charWidth, m.pad * 2 + totalRows * m.lineHeight)
    }

    override fun getMinimumSize(): Dimension {
        val pref = preferredSize
        return Dimension(0, pref.height)
    }

    override fun getMaximumSize(): Dimension {
        val pref = preferredSize
        return Dimension(Int.MAX_VALUE, pref.height)
    }

    /** Returns the [WallLine] at pixel [y], or null when [y] falls outside the diff rows (padding or footer). */
    private fun showContextAt(e: MouseEvent) {
        val show = onContext ?: return
        if (!e.isPopupTrigger || e.isConsumed) return
        requestFocusInWindow()
        show(lineAt(e.y)?.takeIf { it.old != null || it.new != null }, RelativePoint(e))
        e.consume()
    }

    internal fun lineAt(y: Int): WallLine? {
        val m = measure()
        if (y < m.pad) return null
        val index = (y - m.pad) / m.lineHeight
        return block.lines.getOrNull(index)
    }

    internal fun canLoadMore(): Boolean = block.hiddenLines > 0 && block.loadMore != null

    internal fun isFooterAt(y: Int): Boolean {
        if (!canLoadMore()) return false
        val m = measure()
        val footerTop = m.pad + block.lines.size * m.lineHeight
        return y in footerTop until (footerTop + m.lineHeight)
    }

    internal fun loadMoreLines(): Boolean {
        if (!canLoadMore()) return false
        val expanded = wallLoadMoreLines(block)
        if (expanded == block) return false
        block = expanded
        rowSpans = null
        highlightRequested = false
        updateAccessibility()
        revalidate()
        repaint()
        return true
    }

    private fun bindKey(
        stroke: KeyStroke,
        actionKey: String,
        action: () -> Unit,
    ) {
        getInputMap(WHEN_FOCUSED).put(stroke, actionKey)
        actionMap.put(
            actionKey,
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = action()
            },
        )
    }

    private fun updateAccessibility() {
        val lineCount = block.lines.size
        val linesSummary = "$lineCount ${if (lineCount == 1) "line" else "lines"}"
        val moreSummary =
            if (canLoadMore()) {
                ", ${block.hiddenLines} more hidden (press L or click footer to load)"
            } else {
                ""
            }
        accessibleAs(
            "Diff for ${file.path}",
            "$linesSummary$moreSummary. Press Enter to open native diff, or Tab to switch diff blocks.",
        )
    }

    override fun paintComponent(g: Graphics) {
        if (!highlightRequested) {
            highlightRequested = true
            requestHighlight?.invoke(this)
        }
        val m = measure()
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            if (zoom != 1.0) g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            val scheme = m.scheme
            val background = scheme?.defaultBackground ?: UIUtil.getListBackground()
            val foreground = scheme?.defaultForeground ?: UIUtil.getLabelForeground()
            val muted = UIUtil.getContextHelpForeground()
            g2.color = background
            g2.fillRect(0, 0, width, height)
            g2.font = m.textFont

            val clip = g2.clipBounds ?: Rectangle(0, 0, width, height)
            val top = m.pad.toDouble()
            val lineHeight = m.lineHeight
            val ascent = m.fm.ascent
            val from = floor((clip.y - top) / lineHeight).toInt().coerceAtLeast(0)
            val to = (ceil((clip.y + clip.height - top) / lineHeight).toInt() + 1).coerceAtMost(block.lines.size)

            val added = tint(scheme, DiffColors.DIFF_INSERTED, ADDED, background)
            val removed = tint(scheme, DiffColors.DIFF_DELETED, REMOVED, background)
            val spans = rowSpans

            for (index in from until to) {
                val line = block.lines[index]
                val y = m.pad + index * lineHeight
                when (line.kind) {
                    WallLine.Kind.ADDED -> added
                    WallLine.Kind.REMOVED -> removed
                    else -> null
                }?.let {
                    g2.color = it
                    g2.fillRect(0, y, width, lineHeight)
                }
                g2.color =
                    when (line.kind) {
                        WallLine.Kind.HUNK, WallLine.Kind.NOTE -> muted
                        else -> foreground
                    }
                val baseline = (y + ascent).toFloat()
                drawRow(g2, line.text, m.pad.toFloat(), baseline, spans?.getOrNull(index))
            }

            val footer = footerText()
            if (footer != null) {
                val footerY = m.pad + block.lines.size * lineHeight
                if (footerY + lineHeight >= clip.y && footerY <= clip.y + clip.height) {
                    g2.color = if (canLoadMore()) JBUI.CurrentTheme.Link.Foreground.ENABLED else muted
                    g2.drawString(footer, m.pad.toFloat(), (footerY + ascent).toFloat())
                }
            }
            if (isFocusOwner) {
                g2.color = JBUI.CurrentTheme.Focus.focusColor()
                g2.fillRect(0, 0, zoomScaled(2, zoom).coerceAtLeast(2), height)
            }
        } finally {
            g2.dispose()
        }
    }

    private fun drawRow(
        g2: Graphics2D,
        text: String,
        x: Float,
        baseline: Float,
        spans: List<WallSpan>?,
    ) {
        if (spans.isNullOrEmpty()) {
            g2.drawString(text, x, baseline)
            return
        }
        val base = g2.font
        val color = g2.color
        val fonts = styled?.takeIf { it.first == base }?.second ?: mutableMapOf<Int, Font>().also { styled = base to it }
        val context = g2.fontRenderContext
        var at = x
        for ((piece, style) in wallSegments(text, spans)) {
            g2.font = style?.fontStyle?.takeIf { it != Font.PLAIN }?.let { fonts.getOrPut(it) { base.deriveFont(it) } } ?: base
            g2.color = style?.color ?: color
            g2.drawString(piece, at, baseline)
            at += base.getStringBounds(piece, context).width.toFloat()
        }
        g2.font = base
        g2.color = color
    }

    private data class Metrics(
        val scheme: EditorColorsScheme?,
        val textFont: Font,
        val fm: FontMetrics,
        val lineHeight: Int,
        val pad: Int,
        val charWidth: Int,
    )

    private companion object {
        const val PADDING = 8
        const val EMPTY_BLOCK_TEXT = "No diff lines"
        val ADDED = JBColor(0xDDF5E3, 0x2D4535)
        val REMOVED = JBColor(0xF9DEDE, 0x4D3134)

        fun tint(
            scheme: EditorColorsScheme?,
            key: com.intellij.openapi.editor.colors.TextAttributesKey,
            fallback: Color,
            background: Color,
        ): Color = ColorUtil.mix(background, scheme?.getAttributes(key)?.backgroundColor ?: fallback, 0.7)
    }
}

/**
 * Computes, caches, and applies IDE lexer-based syntax highlighting to [SummaryDiffBlockView]s across block reuse and
 * color-scheme changes.
 */
internal class DiffBlockHighlights(
    private val project: Project?,
) : Disposable {
    /** [fingerprint] tells file versions apart, so spans of old content never colour new content of the same length. */
    private data class Key(
        val path: String,
        val fingerprint: String,
        val lineCount: Int,
    )

    private class Entry(
        val key: Key,
        val ref: WeakReference<SummaryDiffBlockView>,
    )

    /** Least recently used first; bounded by [MAX_CACHED], and a path keeps only its latest version's entries. */
    private val cached =
        object : LinkedHashMap<Key, List<List<WallSpan>?>?>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, List<List<WallSpan>?>?>): Boolean = size > MAX_CACHED
        }
    private val pending = linkedMapOf<Key, Pair<ReviewFile, List<WallLine>>>()
    private val attached = mutableListOf<Entry>()
    private var ownedScope: CoroutineScope? = null
    private var worker: Job? = null
    private var subscribed = false
    private var disposed = false
    private var generation = 0

    fun attach(view: SummaryDiffBlockView) {
        if (disposed) return
        val block = view.block
        val key = Key(view.file.path, view.file.fingerprint, block.lines.size)
        attached.removeAll { it.ref.get() == null }
        attached += Entry(key, WeakReference(view))
        if (key in cached) {
            view.rowSpans = cached[key]
            return
        }
        cached.keys.removeAll { it.path == key.path && it.fingerprint != key.fingerprint }
        pending.keys.removeAll { it.path == key.path && it.fingerprint != key.fingerprint }
        val app = ApplicationManager.getApplication() ?: return
        if (!subscribed) {
            subscribed = true
            val bus = project?.messageBus ?: app.messageBus
            bus.connect(this).subscribe(
                EditorColorsManager.TOPIC,
                EditorColorsListener {
                    app.invokeLater({ if (!disposed) rehighlight() }, ModalityState.any())
                },
            )
        }
        pending.putIfAbsent(key, view.file to block.lines)
        startWorker()
    }

    private fun startWorker() {
        if (pending.isEmpty() || worker?.isActive == true) return
        val scope = ownedScope ?: uiCoroutineScope(project).also { ownedScope = it }
        worker =
            scope.launch(ModalityState.defaultModalityState().asContextElement()) {
                while (pending.isNotEmpty()) {
                    ensureActive()
                    val gen = generation
                    val scheme = EditorColorsManager.getInstance().globalScheme
                    val (key, entry) = pending.entries.first()
                    val (file, lines) = entry
                    try {
                        val spans =
                            runCatchingReported(LOG, "Could not highlight ${key.path}") {
                                withContext(Dispatchers.Default) {
                                    readAction {
                                        val (lastBefore, lastAfter) = wallSideExtents(lines)
                                        if (lastBefore == 0 && lastAfter == 0) return@readAction null
                                        val before =
                                            WallSyntax.side(
                                                project,
                                                file.previousPath ?: file.path,
                                                file.before,
                                                lastBefore,
                                                scheme,
                                            )
                                        val after = WallSyntax.side(project, file.path, file.after, lastAfter, scheme)
                                        if (before == null && after == null) null else wallRowSpans(lines, before, after)
                                    }
                                }
                            }.getOrNull()
                        if (gen == generation && !disposed && key in pending) {
                            cached[key] = spans
                            attached.removeAll { it.ref.get() == null }
                            for (item in attached) {
                                if (item.key == key) item.ref.get()?.rowSpans = spans
                            }
                        }
                    } finally {
                        if (gen == generation && !disposed) pending.remove(key)
                    }
                }
            }
    }

    private fun rehighlight() {
        generation++
        worker?.cancel()
        worker = null
        cached.clear()
        pending.clear()
        val live = attached.mapNotNull { it.ref.get() }
        attached.clear()
        for (view in live) attach(view)
    }

    fun clear() {
        generation++
        worker?.cancel()
        worker = null
        cached.clear()
        pending.clear()
        attached.clear()
    }

    override fun dispose() {
        disposed = true
        clear()
        ownedScope?.cancel()
        ownedScope = null
    }

    private companion object {
        val LOG = logger<DiffBlockHighlights>()
        const val MAX_CACHED = 256
    }
}
