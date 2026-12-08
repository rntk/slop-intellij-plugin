package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.util.IdentityHashMap
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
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

/**
 * The source cards of the Atoms view's margin: a summary sentence's cited snippet, a whole file's source or diff, or every
 * file of a topic. Each is built at the margin note's [scale], with its cited rows highlighted, and never grows taller than
 * [maxHeight] (it scrolls instead). Code and diffs navigate to the IDE like the document's own.
 */
internal class AtomSourceCards(
    private val project: Project?,
    private val highlights: SourceSyntaxHighlights?,
    private val openFile: ((String) -> Unit)? = null,
    private val indexes: AtomSourceIndexCache = AtomSourceIndexCache(),
    private val maxHeight: () -> Int,
) {
    /** The rows [rows] stand for in [file], each window padded with a little context, separated by "…". */
    fun snippet(
        file: ReviewSource,
        rows: AtomSentenceRows,
        title: String,
        sentence: String?,
        width: Int,
        scale: Double,
    ): JComponent {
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
            body.add(view(file, window, highlighted, scale))
        }
        val header =
            listOfNotNull(
                label(title, JBFont.label().asBold(), null, scale),
                label(
                    "${file.path} · ${rowsLabel(rows.rows, rows.kind)}${if (rows.wholeUnit) " · whole unit" else ""}",
                    JBFont.small(),
                    UIUtil.getContextHelpForeground(),
                    scale,
                ),
                sentence?.let { wrapped(it.trim(), width, JBFont.label().deriveFont(Font.ITALIC), scale) },
            )
        return frame(header, body, scale).apply { name = "atom-snippet" }
    }

    /** The whole of [file]: its complete source or its diff. */
    fun file(
        file: ReviewSource,
        width: Int,
        scale: Double,
    ): JComponent {
        val header =
            listOf(
                label(file.path, JBFont.label().asBold(), null, scale),
                label(
                    (listOf(if (file is PatchSource) "Whole diff" else "Whole file") + file.facts).joinToString(" · "),
                    JBFont.small(),
                    UIUtil.getContextHelpForeground(),
                    scale,
                ),
            )
        val body = column(scale)
        body.add(view(file, null, emptySet(), scale))
        return frame(header, body, scale).apply { name = "atom-file" }
    }

    /** Every file of a topic, a page of [FILES_PAGE] at a time behind a "Show N more files" link; views materialize on demand. */
    fun files(
        title: String,
        subtitle: String,
        files: List<ReviewSource>,
        width: Int,
        scale: Double,
    ): JComponent {
        val header =
            listOf(
                wrapped(title, width, JBFont.label().asBold(), scale),
                label(subtitle, JBFont.small(), UIUtil.getContextHelpForeground(), scale),
            )
        val body = column(scale)
        var shown = 0
        var scrollPane: JBScrollPane? = null
        var materializing = false

        class LazySlot(
            val file: ReviewSource,
            val panel: JPanel,
        ) {
            var materialized = false

            fun materialize(): Boolean {
                if (materialized) return false
                materialized = true
                panel.removeAll()
                panel.add(label(file.path, JBFont.small().asBold(), null, scale))
                panel.add(view(file, null, emptySet(), scale))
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
                    body.add(label(file.path, JBFont.small().asBold(), null, scale))
                    body.add(view(file, null, emptySet(), scale))
                } else {
                    val panel = column(scale).apply { name = "atom-file-slot" }
                    val slot = LazySlot(file, panel)
                    panel.add(label(file.path, JBFont.small().asBold(), null, scale))
                    panel.add(
                        ActionLink("Show file") {
                            if (slot.materialize()) {
                                body.revalidate()
                                body.repaint()
                            }
                        }.apply {
                            name = "atom-file-show"
                            font = JBFont.small().zoomed(scale)
                        },
                    )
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
        return frame(header, body, scale) { scroll ->
            scrollPane = scroll
            scroll.viewport.addChangeListener(ChangeListener { materializeVisible() })
        }.apply { name = "atom-files" }
    }

    private fun view(
        file: ReviewSource,
        window: IntRange?,
        highlighted: Set<Int>,
        scale: Double,
    ): JComponent {
        if (file is PatchSource) {
            if (window != null) {
                val index = indexes.patchIndex(file.patch)
                return PatchView(file.patch, 0, scale, window, highlighted, maxLines = window.count(), index = index).apply {
                    enableNavigation(project, file)
                }
            }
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

    private fun frame(
        header: List<JComponent>,
        body: JComponent,
        scale: Double,
        configureScroll: (JBScrollPane) -> Unit = {},
    ): JComponent {
        val top =
            JPanel(VerticalLayout(zoomScaled(2, scale))).apply {
                isOpaque = false
                border = pixelBorder(0, 0, zoomScaled(4, scale), 0)
                header.forEach(::add)
            }
        val scroll =
            JBScrollPane(body).apply {
                border = null
                isOpaque = false
                viewport.isOpaque = false
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
                verticalScrollBar.unitIncrement = zoomScaled(16, scale)
                horizontalScrollBar.unitIncrement = zoomScaled(16, scale)
            }
        configureScroll(scroll)
        val cap = maxHeight
        return object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension {
                val preferred = super.getPreferredSize()
                // A horizontal bar for long lines takes room below the code.
                val wide = scroll.viewport.width > 0 && body.preferredSize.width > scroll.viewport.width
                val bar = if (wide) scroll.horizontalScrollBar.preferredSize.height else 0
                return Dimension(preferred.width, minOf(preferred.height + bar, cap().coerceAtLeast(zoomScaled(MIN_HEIGHT, scale))))
            }
        }.apply {
            background = UIUtil.getListBackground()
            border =
                JBUI.Borders.compound(
                    MatteBorder(0, zoomScaled(2, scale), 0, 0, JBUI.CurrentTheme.Focus.focusColor()),
                    pixelBorder(
                        zoomScaled(4, scale),
                        zoomScaled(DocumentColumnsPanel.NOTE_INSET, scale),
                        zoomScaled(4, scale),
                        zoomScaled(4, scale),
                    ),
                )
            add(top, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }
    }

    private fun label(
        text: String,
        font: Font,
        color: java.awt.Color?,
        scale: Double,
    ) = JLabel(text).apply {
        this.font = font.zoomed(scale)
        color?.let { foreground = it }
        toolTipText = text
    }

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

    companion object {
        /** Files a topic's card builds before its "Show more" link. */
        const val FILES_PAGE = 20

        /** Files materialized immediately per page; the rest wait until scrolled near or clicked. */
        const val INITIAL_FILES = 3
        private const val PRELOAD_MARGIN = 120
        private const val MIN_HEIGHT = 120
    }
}
