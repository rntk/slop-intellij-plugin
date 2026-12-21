package dev.insight.review.ui

import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.review.ReviewSource
import dev.insight.review.ui.AtomSourceCards.Companion.FILES_PAGE
import dev.insight.review.ui.AtomSourceCards.Companion.FILE_BLOCK_MAX_HEIGHT
import dev.insight.review.ui.AtomSourceCards.Companion.INITIAL_FILES
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JViewport
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable

/** The source tab of a topic preview, which pages files and builds viewers as their rows approach the viewport. */
internal class TopicFilesBody(
    private val files: List<ReviewSource>,
    private val scale: Double,
    private val maxHeight: () -> Int,
    private val fileBlock: (ReviewSource, Double, () -> Int, (Int) -> Unit) -> Pair<JComponent, Int>,
    private val fileTitle: (ReviewSource, Double) -> JComponent,
    private val onWantedWidthChanged: (() -> Unit)?,
) {
    private class LazySlot(
        val file: ReviewSource,
        val panel: JPanel,
        var materialized: Boolean = false,
    )

    private val gap = zoomScaled(FILE_GAP, scale)
    val component = WidthTrackingColumn(gap, zoomScaled(16, scale))
    var wantedWidth = 0
        private set

    private val sharing = minOf(files.size, FILES_PAGE).coerceAtLeast(1)
    private val lazySlots = mutableListOf<LazySlot>()
    private var shown = 0
    private var moreLink: ActionLink? = null
    private var materializing = false
    private var card: AtomSourceCard? = null

    init {
        showMore()
    }

    fun attach(card: AtomSourceCard) {
        this.card = card
        val scroll = checkNotNull(card.scroll)
        scroll.horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        scroll.viewport.addChangeListener { materializeVisible(scroll.viewport) }
    }

    private fun blockCap(): Int {
        val room = card?.bodyRoom() ?: maxHeight()
        return maxOf(zoomScaled(FILE_BLOCK_MAX_HEIGHT, scale), (room - gap * (sharing - 1)) / sharing)
    }

    private fun buildBlock(file: ReviewSource): JComponent {
        val (block, width) =
            fileBlock(file, scale, ::blockCap) { width ->
                val previousWidth = wantedWidth
                wantedWidth = maxOf(wantedWidth, width)
                refreshColumn()
                notifyWidthChange(previousWidth)
            }
        wantedWidth = maxOf(wantedWidth, width)
        return block
    }

    private fun materialize(slot: LazySlot) {
        slot.materialized = true
        val block = buildBlock(slot.file)
        slot.panel.removeAll()
        slot.panel.add(block, BorderLayout.CENTER)
        slot.panel.revalidate()
        slot.panel.repaint()
    }

    private fun materializeVisible(viewport: JViewport) {
        if (materializing) return
        val view = viewport.viewRect
        if (view.height <= 0) return
        val limitY = view.y + view.height + zoomScaled(PRELOAD_MARGIN, scale)
        val previousWidth = wantedWidth
        var extraHeight = 0
        var changed = false
        materializing = true
        try {
            for (slot in lazySlots) {
                if (slot.materialized) continue
                val slotHeight = slot.panel.height
                if (!topicSlotVisible(slot.panel.y, slotHeight, extraHeight, limitY)) break
                materialize(slot)
                // Swing still reports the placeholder positions until the column is laid out again.
                extraHeight += (slot.panel.preferredSize.height - slotHeight).coerceAtLeast(0)
                changed = true
            }
            if (changed) refreshColumn()
        } finally {
            materializing = false
        }
        notifyWidthChange(previousWidth)
    }

    private fun showMore() {
        val previousWidth = wantedWidth
        moreLink?.let(component::remove)
        val next = files.subList(shown, minOf(files.size, shown + FILES_PAGE))
        next.forEachIndexed { index, file ->
            component.add(if (index < INITIAL_FILES) buildBlock(file) else placeholder(file))
        }
        shown += next.size
        val left = files.size - shown
        moreLink =
            if (left > 0) {
                ActionLink("Show ${pluralCount(minOf(left, FILES_PAGE), "more file")}${if (left > FILES_PAGE) " of $left" else ""}") {
                    showMore()
                }.apply {
                    name = "atom-files-more"
                    font = JBFont.small().zoomed(scale)
                }
            } else {
                null
            }
        moreLink?.let(component::add)
        refreshColumn()
        notifyWidthChange(previousWidth)
    }

    private fun placeholder(file: ReviewSource): JPanel {
        val panel =
            JPanel(BorderLayout()).apply {
                name = "atom-file-slot"
                isOpaque = false
            }
        val slot = LazySlot(file, panel)
        val showFile =
            ActionLink("Show file") {
                if (!slot.materialized) {
                    val previousWidth = wantedWidth
                    materialize(slot)
                    refreshColumn()
                    notifyWidthChange(previousWidth)
                }
            }.apply {
                name = "atom-file-show"
                font = JBFont.small().zoomed(scale)
                border = pixelBorder(zoomScaled(2, scale), zoomScaled(4, scale), zoomScaled(2, scale), 0)
            }
        panel.add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.customLine(JBColor.border(), 1)
                add(fileTitle(file, scale), BorderLayout.NORTH)
                add(showFile, BorderLayout.CENTER)
            },
            BorderLayout.CENTER,
        )
        lazySlots += slot
        return panel
    }

    private fun refreshColumn() {
        component.revalidate()
        component.repaint()
    }

    private fun notifyWidthChange(previousWidth: Int) {
        if (card != null && wantedWidth > previousWidth) onWantedWidthChanged?.invoke()
    }

    private companion object {
        const val FILE_GAP = 8
        const val PRELOAD_MARGIN = 120
    }
}

internal fun topicSlotVisible(
    top: Int,
    height: Int,
    extraHeight: Int,
    limitY: Int,
): Boolean = height > 0 && top + extraHeight <= limitY

/** Uses the viewport's width, so individual blocks can scroll horizontally within the column. */
internal class WidthTrackingColumn(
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
