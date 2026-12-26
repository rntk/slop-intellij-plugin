package dev.insight.review.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.ui.UiMotion
import dev.insight.ui.firstFocus
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.accessibility.Accessible
import javax.accessibility.AccessibleAction
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.accessibility.AccessibleStateSet
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A small fact shown on a tile: [value] large (e.g. "12"), [label] small beside/below it (e.g. "files"). */
internal data class ReviewTileStat(
    val value: String,
    val label: String,
)

/** One tile: a stable [id], its [title], a one- or two-sentence [hint], an optional [footer] control, and what a click does. */
internal class ReviewTile(
    val id: String,
    val title: String,
    val hint: String,
    val footer: JComponent? = null,
    val open: () -> Unit,
)

/**
 * A grid of clickable tiles, one per view of a review. Tiles wrap to the available width (a tile is MIN_TILE_WIDTH..MAX_TILE_WIDTH
 * wide, all tiles in a row the same height). Clicking an enabled tile, or pressing Enter/Space on a focused one, calls its open.
 * All methods are EDT-only.
 */
internal class ReviewTileGrid(
    tiles: List<ReviewTile>,
    accessibleName: String? = null,
) : JPanel(TileGridLayout()),
    Scrollable {
    /** The tiles in order; each tile component has name "review-tile-<id>" (for tests) and accessibleName = title. */
    val tiles: List<ReviewTile> = tiles.toList()

    private val cards: Map<String, TileCard>

    val tileComponents: Map<String, JComponent>

    var selectedId: String? = null
        private set

    var focusedId: String? = null
        private set

    /** The tile to return to once tiles can be opened again, while the grid itself holds the keyboard for it. */
    private var parkedId: String? = null

    var onMovePastTop: ((centerX: Int) -> Boolean)? = null
    var onMovePastBottom: ((centerX: Int) -> Boolean)? = null

    init {
        isOpaque = false
        if (accessibleName != null) {
            getAccessibleContext().accessibleName = accessibleName
        }
        val byId = LinkedHashMap<String, TileCard>()
        val total = this.tiles.size
        for ((index, tile) in this.tiles.withIndex()) {
            val card =
                TileCard(tile, index, total, ::moveFocusFrom) { focused ->
                    focusedId = focused.tile.id
                }
            byId[tile.id] = card
            add(card)
        }
        cards = byId
        tileComponents = byId
    }

    init {
        firstFocus { preferredFocusTarget() }
    }

    private fun navigableCards(): List<TileCard> = cards.values.filter { it.tileEnabled && it.isVisible }

    fun preferredFocusTarget(): JComponent? {
        val enabled = navigableCards()
        if (enabled.isEmpty()) return null
        return focusedId?.let { id -> enabled.firstOrNull { it.tile.id == id } }
            ?: selectedId?.let { id -> enabled.firstOrNull { it.tile.id == id } }
            ?: enabled.first()
    }

    fun focusTile(id: String): Boolean {
        val card = cards[id]?.takeIf { it.tileEnabled && it.isVisible } ?: return false
        focusCard(card)
        return true
    }

    fun focusPreferred(): Boolean {
        val target = preferredFocusTarget() as? TileCard ?: return false
        focusCard(target)
        return true
    }

    fun focusColumnNearest(
        centerX: Int,
        fromTop: Boolean,
    ): Boolean {
        val rows = rowsOf(navigableCards())
        if (rows.isEmpty()) return false
        val targetRow = if (fromTop) rows.first() else rows.last()
        val card = targetRow.minByOrNull { abs((it.x + it.width / 2) - centerX) } ?: return false
        focusCard(card)
        return true
    }

    private fun focusCard(card: TileCard) {
        focusedId = card.tile.id
        card.scrollIntoView()
        card.requestFocusInWindow()
        card.repaint()
    }

    private fun rowsOf(enabled: List<TileCard>): List<List<TileCard>> =
        enabled
            .groupBy { it.y }
            .toSortedMap()
            .values
            .map { row -> row.sortedBy { it.x } }

    private fun moveFocusFrom(
        source: TileCard,
        keyCode: Int,
    ) {
        val enabled = navigableCards()
        if (enabled.isEmpty()) return
        val sourceCenterX = source.x + source.width / 2
        when (keyCode) {
            KeyEvent.VK_HOME -> focusCard(enabled.first())
            KeyEvent.VK_END -> focusCard(enabled.last())
            KeyEvent.VK_LEFT -> {
                val idx = enabled.indexOf(source)
                val next = if (idx > 0) enabled[idx - 1] else enabled.last()
                focusCard(next)
            }
            KeyEvent.VK_RIGHT -> {
                val idx = enabled.indexOf(source)
                val next = if (idx >= 0 && idx + 1 < enabled.size) enabled[idx + 1] else enabled.first()
                focusCard(next)
            }
            KeyEvent.VK_UP, KeyEvent.VK_DOWN -> {
                val rows = rowsOf(enabled)
                val rowIdx = rows.indexOfFirst { row -> source in row }
                if (rowIdx < 0) {
                    focusCard(enabled.first())
                    return
                }
                val targetRowIdx = if (keyCode == KeyEvent.VK_DOWN) rowIdx + 1 else rowIdx - 1
                if (targetRowIdx in rows.indices) {
                    val next = rows[targetRowIdx].minByOrNull { abs((it.x + it.width / 2) - sourceCenterX) }
                    if (next != null) focusCard(next)
                } else if (keyCode == KeyEvent.VK_UP) {
                    onMovePastTop?.invoke(sourceCenterX)
                } else {
                    onMovePastBottom?.invoke(sourceCenterX)
                }
            }
            KeyEvent.VK_PAGE_UP, KeyEvent.VK_PAGE_DOWN -> {
                val rows = rowsOf(enabled)
                val rowIdx = rows.indexOfFirst { row -> source in row }
                if (rowIdx < 0) {
                    focusCard(enabled.first())
                    return
                }
                val rowStep =
                    ((parent as? JViewport)?.height ?: height)
                        .let { vh -> max(1, vh / max(1, source.height + JBUI.scale(TILE_GAP))) }
                val targetRowIdx =
                    if (keyCode == KeyEvent.VK_PAGE_DOWN) {
                        min(rows.lastIndex, rowIdx + rowStep)
                    } else {
                        max(0, rowIdx - rowStep)
                    }
                val next = rows[targetRowIdx].minByOrNull { abs((it.x + it.width / 2) - sourceCenterX) }
                if (next != null) focusCard(next)
            }
        }
    }

    /** Replaces the stats shown at the bottom of tile [id]; empty hides the stats row. */
    fun setStats(
        id: String,
        stats: List<ReviewTileStat>,
    ) {
        val card = cards[id] ?: return
        if (!card.setStats(stats)) return
        revalidate()
        repaint()
    }

    /** Disabled tiles are greyed, not clickable, and show [reason] as tooltip when given; enabled ones show the hint as tooltip. */
    fun setTileEnabled(
        id: String,
        enabled: Boolean,
        reason: String? = null,
    ) = setTilesEnabled(listOf(id), enabled, reason)

    /**
     * [setTileEnabled] for several tiles at once. A focused tile that gets disabled hands the keyboard on first (see
     * [focusHandoff]), so that focus never leaves the tab, where IDE actions such as Close Tab look for it.
     */
    fun setTilesEnabled(
        ids: Collection<String>,
        enabled: Boolean,
        reason: String? = null,
    ) {
        if (!enabled) {
            focusHandoff(ids)?.let { target ->
                if (target is TileCard) {
                    focusCard(target)
                } else {
                    parkedId = focusedId
                    target.requestFocusInWindow()
                }
            }
        }
        val allCards = cards.values.toList()
        for (card in ids.mapNotNull { cards[it] }) {
            card.setTileEnabled(enabled, reason)
            if (!enabled && focusedId == card.tile.id) {
                val cardIdx = allCards.indexOf(card)
                val fallback =
                    allCards.drop(cardIdx + 1).firstOrNull { it.tileEnabled && it.isVisible }
                        ?: allCards.take(cardIdx).lastOrNull { it.tileEnabled && it.isVisible }
                focusedId = fallback?.tile?.id
            }
        }
        if (enabled && isFocusOwner) {
            if (parkedId?.let { focusTile(it) } != true) focusPreferred()
        }
        repaint()
    }

    /**
     * Where the keyboard goes before the tiles [disabling] are disabled: the next tile that stays enabled, else the previous
     * one, else this grid. Null when none of them has focus.
     */
    internal fun focusHandoff(disabling: Collection<String>): JComponent? {
        val allCards = cards.values.toList()
        val ownerIdx = allCards.indexOfFirst { it.tile.id in disabling && it.isFocusOwner }
        if (ownerIdx < 0) return null
        val stays = { card: TileCard -> card.tile.id !in disabling && card.tileEnabled && card.isVisible }
        return allCards.drop(ownerIdx + 1).firstOrNull(stays) ?: allCards.take(ownerIdx).lastOrNull(stays) ?: this
    }

    fun isTileEnabled(id: String): Boolean = cards[id]?.tileEnabled ?: false

    /** Highlights the tile of the currently shown view (accent border); null clears. */
    fun setSelected(id: String?) {
        val next = id?.takeIf { it in cards }
        selectedId = next
        for ((cardId, card) in cards) card.setTileSelected(cardId == next)
    }

    /** Clicks tile [id] as a user would: no-op when disabled. */
    fun click(id: String) {
        cards[id]?.activate()
    }

    // Scrollable: follow the viewport width, scroll vertically only.
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(
        visibleRect: Rectangle,
        orientation: Int,
        direction: Int,
    ): Int = JBUI.scale(16)

    override fun getScrollableBlockIncrement(
        visibleRect: Rectangle,
        orientation: Int,
        direction: Int,
    ): Int = max(JBUI.scale(16), if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width)

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false

    companion object {
        const val MIN_TILE_WIDTH = 220
        const val MAX_TILE_WIDTH = 340

        internal const val TILE_GAP = 12
        internal const val MIN_TILE_HEIGHT = 120
    }
}

/** Wraps tiles into rows: as many columns as fit at the minimum width, stretched up to the maximum; rows share one height. */
private class TileGridLayout : LayoutManager {
    override fun addLayoutComponent(
        name: String?,
        comp: java.awt.Component?,
    ) {}

    override fun removeLayoutComponent(comp: java.awt.Component?) {}

    override fun preferredLayoutSize(parent: java.awt.Container): Dimension =
        synchronized(parent.treeLock) {
            val insets = parent.insets
            val horizontal = insets.left + insets.right
            var width = (parent.parent as? JViewport)?.width ?: parent.width
            if (width <= 0) {
                val gap = JBUI.scale(ReviewTileGrid.TILE_GAP)
                width = 3 * JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH) + 2 * gap + horizontal
            }
            val height = arrange(parent, width, place = false)
            Dimension(width, height)
        }

    override fun minimumLayoutSize(parent: java.awt.Container): Dimension =
        synchronized(parent.treeLock) {
            val insets = parent.insets
            Dimension(
                JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH) + insets.left + insets.right,
                JBUI.scale(ReviewTileGrid.MIN_TILE_HEIGHT) + insets.top + insets.bottom,
            )
        }

    override fun layoutContainer(parent: java.awt.Container) {
        synchronized(parent.treeLock) { arrange(parent, parent.width, place = true) }
    }

    /** Returns the total height (insets included); positions the tiles when [place]. */
    private fun arrange(
        parent: java.awt.Container,
        width: Int,
        place: Boolean,
    ): Int {
        val insets = parent.insets
        val comps = parent.components.filter { it.isVisible }
        if (comps.isEmpty()) return insets.top + insets.bottom
        val gap = JBUI.scale(ReviewTileGrid.TILE_GAP)
        val minW = JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH)
        val maxW = JBUI.scale(ReviewTileGrid.MAX_TILE_WIDTH)
        val minH = JBUI.scale(ReviewTileGrid.MIN_TILE_HEIGHT)
        val avail = max(1, width - insets.left - insets.right)
        val cols = ((avail + gap) / (minW + gap)).coerceIn(1, comps.size)
        val tileW = min(maxW, max(1, (avail - (cols - 1) * gap) / cols))
        var y = insets.top
        for ((rowIndex, row) in comps.chunked(cols).withIndex()) {
            if (rowIndex > 0) y += gap
            val rowH =
                row.maxOf { c ->
                    max(minH, (c as? TileCard)?.heightForWidth(tileW) ?: c.getPreferredSize().height)
                }
            if (place) {
                var x = insets.left
                for (c in row) {
                    c.setBounds(x, y, tileW, rowH)
                    x += tileW + gap
                }
            }
            y += rowH
        }
        return y + insets.bottom
    }
}

/** A text area that never takes mouse events, so clicks and tooltips reach the card underneath. */
private class PassThroughTextArea : JTextArea() {
    override fun contains(
        x: Int,
        y: Int,
    ): Boolean = false
}

private class TileCard(
    val tile: ReviewTile,
    private val index: Int,
    private val total: Int,
    private val onMoveFocus: (TileCard, Int) -> Unit,
    private val onFocused: (TileCard) -> Unit,
) : JPanel(null) {
    var tileEnabled: Boolean = true
        private set
    private var hovered = false
    private var pressed = false
    private var selected = false
    private var hoverProgress = 0f
    private var disabledReason: String? = null
    private var currentStats: List<ReviewTileStat> = emptyList()

    /** The value label of each shown stat, in order. */
    private val statValues = mutableListOf<JLabel>()

    private val hoverTimer =
        Timer(HOVER_FRAME_MS) {
            val target = if (hovered && tileEnabled) 1f else 0f
            val step = HOVER_STEP
            hoverProgress =
                when {
                    UiMotion.isReducedMotionEnabled() -> target
                    hoverProgress < target -> min(target, hoverProgress + step)
                    else -> max(target, hoverProgress - step)
                }
            repaint()
            if (hoverProgress == target) stopHoverTimer()
        }.apply { isCoalesce = true }

    private fun stopHoverTimer() {
        if (hoverTimer.isRunning) hoverTimer.stop()
    }

    private fun animateHover() {
        if (UiMotion.isReducedMotionEnabled()) {
            hoverProgress = if (hovered && tileEnabled) 1f else 0f
            repaint()
            return
        }
        if (!hoverTimer.isRunning) hoverTimer.start()
    }

    private val titleArea = textArea(tile.title, scaledFont(JBFont.label().asBold().biggerOn(2f), 1.1f), strong = true)
    private val hintArea = textArea(tile.hint, scaledFont(JBFont.small(), 1.2f), strong = false)
    private val footer: JComponent? = tile.footer
    private val statusArea =
        textArea("", JBFont.small(), strong = false).apply {
            name = "review-tile-status"
            isVisible = false
        }
    private val statsPanel =
        JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            isVisible = false
        }

    init {
        name = "review-tile-${tile.id}"
        getAccessibleContext().accessibleName = tile.title
        isOpaque = false
        isFocusable = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        toolTipText = tile.hint
        add(titleArea)
        add(hintArea)
        if (footer != null) add(footer)
        add(statusArea)
        add(statsPanel)
        updateAccessibleDescription()

        val mouse =
            object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = tileEnabled
                    animateHover()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    pressed = false
                    animateHover()
                }

                override fun mousePressed(e: MouseEvent) {
                    if (tileEnabled && SwingUtilities.isLeftMouseButton(e)) {
                        requestFocusInWindow()
                        pressed = true
                    } else {
                        pressed = false
                    }
                    repaint()
                }

                override fun mouseReleased(e: MouseEvent) {
                    val fire = pressed && SwingUtilities.isLeftMouseButton(e) && contains(e.point)
                    pressed = false
                    repaint()
                    if (fire) activate()
                }
            }
        addMouseListener(mouse)
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    onFocused(this@TileCard)
                    scrollIntoView()
                    repaint()
                }

                override fun focusLost(e: FocusEvent) = repaint()
            },
        )
        val activateAction =
            object : AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent?) = activate()
            }
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "activate-tile")
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "activate-tile")
        actionMap.put("activate-tile", activateAction)
        for (
        keyCode in listOf(
            KeyEvent.VK_LEFT,
            KeyEvent.VK_RIGHT,
            KeyEvent.VK_UP,
            KeyEvent.VK_DOWN,
            KeyEvent.VK_HOME,
            KeyEvent.VK_END,
            KeyEvent.VK_PAGE_UP,
            KeyEvent.VK_PAGE_DOWN,
        )
        ) {
            val actionKey = "move-tile-$keyCode"
            inputMap.put(KeyStroke.getKeyStroke(keyCode, 0), actionKey)
            actionMap.put(
                actionKey,
                object : AbstractAction() {
                    override fun actionPerformed(e: java.awt.event.ActionEvent?) = onMoveFocus(this@TileCard, keyCode)
                },
            )
        }
    }

    fun scrollIntoView() {
        val parentComp = parent as? JComponent ?: return
        if (width <= 0 || height <= 0) return
        val margin = JBUI.scale(8)
        val rx = max(0, x - margin)
        val ry = max(0, y - margin)
        val rw = min(parentComp.width - rx, width + 2 * margin)
        val rh = min(parentComp.height - ry, height + 2 * margin)
        if (rw > 0 && rh > 0) {
            parentComp.scrollRectToVisible(Rectangle(rx, ry, rw, rh))
        }
    }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext =
                object : AccessibleJPanel(), AccessibleAction {
                    override fun getAccessibleRole(): AccessibleRole = AccessibleRole.PUSH_BUTTON

                    override fun getAccessibleStateSet(): AccessibleStateSet {
                        val states = super.getAccessibleStateSet()
                        if (selected) states.add(AccessibleState.SELECTED)
                        if (tileEnabled) {
                            states.add(AccessibleState.ENABLED)
                            states.add(AccessibleState.FOCUSABLE)
                        } else {
                            states.remove(AccessibleState.ENABLED)
                            states.remove(AccessibleState.FOCUSABLE)
                        }
                        return states
                    }

                    override fun getAccessibleAction(): AccessibleAction = this

                    override fun getAccessibleActionCount(): Int = 1

                    override fun getAccessibleActionDescription(i: Int): String? = if (i == 0) "Open ${tile.title}" else null

                    override fun doAccessibleAction(i: Int): Boolean {
                        if (i != 0 || !tileEnabled) return false
                        activate()
                        return true
                    }
                }
        }
        return accessibleContext
    }

    override fun removeNotify() {
        stopHoverTimer()
        super.removeNotify()
    }

    fun activate() {
        if (tileEnabled) tile.open()
    }

    fun setTileEnabled(
        enabled: Boolean,
        reason: String?,
    ) {
        val wasEnabled = tileEnabled
        tileEnabled = enabled
        disabledReason = reason?.takeIf { it.isNotBlank() }
        if (!enabled) {
            hovered = false
            pressed = false
            animateHover()
        }
        statusArea.text = disabledReason.orEmpty()
        statusArea.foreground = UIUtil.getInactiveTextColor()
        statusArea.isVisible = !enabled && disabledReason != null
        footer?.isEnabled = enabled
        isFocusable = enabled
        cursor = Cursor.getPredefinedCursor(if (enabled) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
        toolTipText = if (enabled) tile.hint else reason ?: tile.hint
        updateAccessibleDescription()
        if (wasEnabled != enabled) {
            getAccessibleContext().firePropertyChange(
                AccessibleContext.ACCESSIBLE_STATE_PROPERTY,
                if (wasEnabled) AccessibleState.ENABLED else null,
                if (enabled) AccessibleState.ENABLED else null,
            )
        }
        revalidate()
        repaint()
    }

    fun setTileSelected(value: Boolean) {
        if (selected == value) return
        selected = value
        getAccessibleContext().firePropertyChange(
            AccessibleContext.ACCESSIBLE_STATE_PROPERTY,
            if (value) null else AccessibleState.SELECTED,
            if (value) AccessibleState.SELECTED else null,
        )
        repaint()
    }

    /**
     * Shows [stats]; false when they equal the shown ones. Runs refresh every tile several times a second, so only
     * new values are set in place, and the row is rebuilt only when its stats change in number or label.
     */
    fun setStats(stats: List<ReviewTileStat>): Boolean {
        if (stats == currentStats) return false
        val sameShape = stats.size == currentStats.size && stats.indices.all { stats[it].label == currentStats[it].label }
        currentStats = stats
        if (sameShape) {
            stats.forEachIndexed { index, stat -> statValues[index].text = stat.value }
        } else {
            statsPanel.removeAll()
            statValues.clear()
            for ((index, stat) in stats.withIndex()) {
                if (index > 0) statsPanel.add(Box.createHorizontalStrut(JBUI.scale(16)))
                statsPanel.add(statView(stat))
            }
            statsPanel.isVisible = stats.isNotEmpty()
        }
        updateAccessibleDescription()
        statsPanel.revalidate()
        revalidate()
        repaint()
        return true
    }

    private fun updateAccessibleDescription() {
        val parts = mutableListOf(tile.hint)
        if (!tileEnabled && disabledReason != null) parts += disabledReason!!
        if (currentStats.isNotEmpty()) parts += currentStats.joinToString(", ") { "${it.value} ${it.label}" }
        parts += "${index + 1} of $total"
        (this as Accessible).accessibleContext.accessibleDescription = parts.joinToString(". ")
    }

    private fun statView(stat: ReviewTileStat): JComponent {
        val box = JPanel()
        box.layout = BoxLayout(box, BoxLayout.X_AXIS)
        box.isOpaque = false
        box.alignmentY = BOTTOM_ALIGNMENT
        val value = JLabel(stat.value)
        value.name = "review-tile-stat-value"
        value.font = JBFont.label().asBold().biggerOn(8f)
        value.foreground = textColor()
        value.alignmentY = BOTTOM_ALIGNMENT
        statValues += value
        val label = JLabel(stat.label)
        label.name = "review-tile-stat-label"
        label.font = JBFont.small()
        label.foreground = hintColor()
        label.alignmentY = BOTTOM_ALIGNMENT
        label.border = BorderFactory.createEmptyBorder(0, JBUI.scale(4), JBUI.scale(4), 0)
        box.add(value)
        box.add(label)
        return box
    }

    private fun scaledFont(
        base: java.awt.Font,
        factor: Float,
    ): java.awt.Font = base.deriveFont(base.size2D * factor)

    private fun textArea(
        text: String,
        textFont: java.awt.Font,
        strong: Boolean,
    ): JTextArea =
        PassThroughTextArea().apply {
            this.text = text
            font = textFont
            isEditable = false
            isFocusable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = null
            foreground = if (strong) textColor() else hintColor()
        }

    private fun textColor(): Color = JBColor.lazy { if (tileEnabled) UIUtil.getLabelForeground() else UIUtil.getInactiveTextColor() }

    private fun hintColor(): Color = JBColor.lazy { if (tileEnabled) UIUtil.getContextHelpForeground() else UIUtil.getInactiveTextColor() }

    private fun padding(): Int = JBUI.scale(14)

    private fun wrappedHeight(
        area: JTextArea,
        width: Int,
    ): Int {
        area.setSize(max(1, width), 10_000)
        return area.preferredSize.height
    }

    /** Height this tile needs when it is [width] wide (at least the minimum tile height). */
    fun heightForWidth(width: Int): Int {
        val pad = padding()
        val inner = max(1, width - 2 * pad)
        var h = pad + wrappedHeight(titleArea, inner) + JBUI.scale(4) + wrappedHeight(hintArea, inner)
        if (statsPanel.isVisible) h += JBUI.scale(12) + statsPanel.preferredSize.height
        if (statusArea.isVisible) h += JBUI.scale(8) + wrappedHeight(statusArea, inner)
        if (footer != null && footer.isVisible) h += JBUI.scale(10) + footer.preferredSize.height
        h += pad
        return max(JBUI.scale(ReviewTileGrid.MIN_TILE_HEIGHT), h)
    }

    override fun getPreferredSize(): Dimension =
        if (isPreferredSizeSet) {
            super.getPreferredSize()
        } else {
            val w = JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH)
            Dimension(w, heightForWidth(w))
        }

    override fun getMinimumSize(): Dimension =
        Dimension(JBUI.scale(ReviewTileGrid.MIN_TILE_WIDTH), JBUI.scale(ReviewTileGrid.MIN_TILE_HEIGHT))

    override fun doLayout() {
        val pad = padding()
        val inner = max(1, width - 2 * pad)
        val titleH = wrappedHeight(titleArea, inner)
        titleArea.setBounds(pad, pad, inner, titleH)
        val hintY = pad + titleH + JBUI.scale(4)
        val hintH = wrappedHeight(hintArea, inner)
        hintArea.setBounds(pad, hintY, inner, hintH)
        var bottomY = height - pad
        if (footer != null && footer.isVisible) {
            val footerPref = footer.preferredSize
            val footerH = footerPref.height
            val footerW = min(inner, footerPref.width)
            bottomY -= footerH
            footer.setBounds(pad, max(hintY + hintH + JBUI.scale(6), bottomY), footerW, footerH)
            bottomY -= JBUI.scale(6)
        }
        if (statusArea.isVisible) {
            val statusH = wrappedHeight(statusArea, inner)
            bottomY -= statusH
            statusArea.setBounds(pad, max(hintY + hintH + JBUI.scale(4), bottomY), inner, statusH)
            bottomY -= JBUI.scale(4)
        }
        if (statsPanel.isVisible) {
            val statsH = statsPanel.preferredSize.height
            statsPanel.setBounds(pad, max(hintY + hintH + JBUI.scale(4), bottomY - statsH), inner, statsH)
        }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val arc = JBUI.scale(12).toFloat()
            val focused = isFocusOwner && tileEnabled
            val fillProgress = max(hoverProgress, if (focused) 0.7f else 0f)
            val bg = UiMotion.lerpColor(TILE_BACKGROUND, HOVER_BACKGROUND, fillProgress)
            g2.color = if (pressed && tileEnabled) JBUI.CurrentTheme.ActionButton.pressedBackground() else bg
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))

            val borderWidth =
                when {
                    focused -> JBUIScale.scale(2f)
                    selected -> JBUIScale.scale(1.5f)
                    else -> JBUIScale.scale(1f)
                }
            g2.color =
                when {
                    focused || selected -> JBUI.CurrentTheme.Focus.focusColor()
                    hovered && tileEnabled -> UiMotion.lerpColor(JBColor.border(), JBUI.CurrentTheme.Focus.focusColor(), 0.35f)
                    else -> JBColor.border()
                }
            g2.stroke = BasicStroke(borderWidth)
            g2.draw(
                RoundRectangle2D.Float(
                    borderWidth / 2,
                    borderWidth / 2,
                    width - borderWidth,
                    height - borderWidth,
                    arc,
                    arc,
                ),
            )
            if (focused && selected) {
                val inset = JBUI.scale(4).toFloat()
                g2.color = JBUI.CurrentTheme.Focus.focusColor()
                g2.stroke = BasicStroke(JBUIScale.scale(1.5f))
                g2.draw(
                    RoundRectangle2D.Float(inset, inset, width - 2 * inset, height - 2 * inset, arc - inset, arc - inset),
                )
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val HOVER_FRAME_MS = 16
        const val HOVER_STEP = 0.16f
        val TILE_BACKGROUND: Color = JBColor.namedColor("ReviewTile.background", JBColor(0xFFFFFF, 0x313438))
        val HOVER_BACKGROUND: Color = JBColor.namedColor("ReviewTile.hoverBackground", JBColor(0xEEF3FD, 0x3A3D42))
    }
}
