package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.ColorUtil
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.canvas.onLeftClick
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewVocabulary
import dev.insight.ui.consumeRestoredFocus
import dev.insight.ui.firstFocus
import dev.insight.ui.pixelBorder
import dev.insight.ui.requestRestoredFocus
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.accessibility.AccessibleStateSet
import javax.swing.AbstractAction
import javax.swing.ActionMap
import javax.swing.Icon
import javax.swing.InputMap
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTextArea
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.border.Border
import javax.swing.border.MatteBorder
import javax.swing.text.JTextComponent

internal fun JPopupMenu.addUnfoldAll(unfold: () -> Unit) {
    add(
        JMenuItem(InsightBundle.message("hierarchy.unfold.all")).apply {
            name = "hierarchy-unfold-all"
            addActionListener { unfold() }
        },
    )
}

/**
 * A hierarchy read left to right, like the article hierarchy: broad nodes in the first column, each card as tall as the rows
 * beneath it, and leaves with their summary beside them. Subclasses place the cards; this class draws them.
 */
internal abstract class HierarchyColumnsPanel(
    protected val availableWidth: Int,
    protected val zoom: Double,
    protected val vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
) : JPanel(null) {
    /** One shared width keeps the columns aligned; subclasses set it with [measureCardWidth] before placing cards. */
    protected var cardWidth = 0
    private var right = 0

    /** The card of each node by its summary identity, so a traced match can be scrolled into view. */
    val anchors = mutableMapOf<String, JComponent>()
    val previewScopes = mutableMapOf<JComponent, List<ReviewSource>>()

    protected fun preview(
        component: JComponent,
        files: List<ReviewSource>,
    ) {
        previewScopes[component] = files
    }

    private val stickyHeaders = StickyCardHeaders()
    private val columns = mutableMapOf<Int, MutableList<HierarchyCard>>()

    fun updateStickyHeaders(top: Int) = stickyHeaders.update(top)

    protected fun scaled(n: Int) = zoomScaled(n, zoom)

    protected fun font(base: Font) = base.zoomed(zoom)

    protected val help: Color get() = UIUtil.getContextHelpForeground()
    protected val step get() = cardWidth + scaled(COLUMN_GAP)

    init {
        isOpaque = false
        firstFocus { columns.minByOrNull { it.key }?.value?.firstOrNull() }
    }

    /** Fits the widest name within bounds; longer names wrap. */
    protected fun measureCardWidth(names: List<String>): Int {
        val metrics = getFontMetrics(font(JBFont.label().asBold()).forReviewName())
        val chrome = scaled(RAIL_ACCENT + 2 * CARD_PAD + TOGGLE + 2 * INNER_GAP + DIFF_BUTTON) + 4
        val max = scaled(MAX_CARD_WIDTH)
        var widest = 0
        // Names beyond the widest allowed card cannot widen it, so a huge scope stops measuring at the first such name.
        for (name in names) {
            widest = maxOf(widest, metrics.stringWidth(name))
            if (widest + chrome >= max) break
        }
        return (widest + chrome).coerceIn(scaled(MIN_CARD_WIDTH), max)
    }

    protected fun showEmpty(
        message: String,
        name: String? = null,
    ) {
        val empty = text(message, scaled(320), font(JBFont.label()), help).apply { if (name != null) this.name = name }
        add(empty.apply { setBounds(0, 0, scaled(320), preferredSize.height) })
        preferredSize = Dimension(scaled(320), empty.height)
    }

    /**
     * Cards placed so far, branches included: a huge tree stops at [rowLimit] and offers to show more of the entries it left
     * out. A leaf or a folded branch counts once, with its summary.
     */
    protected var rowsPlaced = 0

    /** The cards this panel may place; the view state grows it a page at a time, and a subclass sets it before placing. */
    protected var rowLimit = MAX_ROWS
    protected val rowsLeft get() = rowLimit - rowsPlaced

    /**
     * A link in place of the [remaining] entries beyond the row limit; [showMore] grows the limit and rebuilds. Returns its
     * height.
     */
    protected fun moreLink(
        remaining: Int,
        column: Int,
        y: Int,
        showMore: () -> Unit,
    ): Int {
        val x = column * step
        val width = (availableWidth - x).coerceAtLeast(scaled(MIN_SUMMARY_WIDTH))
        val link =
            ActionLink("+$remaining more — show more, fold, or pick a level") { showMore() }.apply {
                name = "more:$column:$y"
                font = italic(JBFont.small())
                toolTipText = "Show up to $MAX_ROWS more entries"
                border = pixelBorder(scaled(CARD_PAD) + 2, scaled(NOTE_INSET), scaled(CARD_PAD) + 2, 0)
            }
        val size = link.preferredSize
        add(link.apply { setBounds(x, y, minOf(width, size.width), size.height) })
        right = maxOf(right, x + minOf(width, size.width))
        return size.height
    }

    /** Sizes the panel to the placed rows, [bottom] being the end of the last one plus its gap. */
    protected fun finish(bottom: Int) {
        preferredSize = Dimension(maxOf(availableWidth, right), (bottom - scaled(ROW_GAP)).coerceAtLeast(0))
    }

    /** Summaries are read at length, so they are set larger than the labels around them. */
    protected open fun summaryFont(): Font = font(JBFont.label().asPlain()).let { it.deriveFont(it.size2D * SUMMARY_FONT_SCALE) }

    /**
     * Text beside a leaf or folded card; it starts one column to the right and takes the rest of the width. A traced match is
     * tinted like its row in the outline.
     */
    protected fun note(
        name: String,
        value: String,
        written: Boolean,
        column: Int,
        y: Int,
        mark: TraceMark? = null,
        weights: Map<String, Double>? = null,
    ): JTextComponent {
        val x = column * step
        val width = (availableWidth - x).coerceAtLeast(scaled(MIN_SUMMARY_WIDTH))
        // The top inset matches the cards' so the first line sits level with the card title.
        val inset = scaled(CARD_PAD) + 2
        val note =
            (
                if (written && weights != null) {
                    WrappedSummaryText(value, width - scaled(NOTE_INSET), summaryFont(), weights)
                } else {
                    text(
                        value,
                        width - scaled(NOTE_INSET),
                        if (written) summaryFont() else italic(JBFont.small()),
                        if (written) null else help,
                    )
                }
            ).apply {
                this.name = name
                border = pixelBorder(inset, scaled(NOTE_INSET), inset, 0)
                toolTipText = if (written) "Summary · LLM interpretation" else null
                matchBackground(mark)?.let {
                    isOpaque = true
                    background = it
                }
                if (mark != null) {
                    installTraceDecorationReset(this) {
                        isOpaque = false
                        repaint()
                    }
                }
            }
        val height = note.preferredSize.height
        add(note.apply { setBounds(x, y, width, height) })
        right = maxOf(right, x + width)
        return note
    }

    /**
     * A branch card: the [toggle] (or an empty gutter), an optional icon, the [title] and its file count. Without [select] the
     * card is a placeholder. A [mark] outlines the card on a trace's path, and a [badge] labels a match.
     */
    protected fun branchCard(
        name: String,
        title: String,
        family: String?,
        column: Int,
        files: Int,
        active: Boolean,
        tooltip: String,
        toggle: JComponent?,
        icon: Icon? = null,
        placeholder: Boolean = false,
        mark: TraceMark? = null,
        badge: String? = null,
        caption: String? = null,
        openDiff: (() -> Unit)? = null,
        levelLabel: String? = null,
        review: JComponent? = null,
        summarize: ActionLink? = null,
        select: (() -> Unit)? = null,
    ): JComponent =
        HierarchyCard(name, column, toggle as? FoldGutter).apply {
            isOpaque = true
            background = matchBackground(mark) ?: tint(family, column)
            border = cardBorder(family, active, mark)
            if (mark != null) {
                installTraceDecorationReset(this) {
                    background = tint(family, column)
                    border = cardBorder(family, active)
                    repaint()
                }
            }
            toolTipText = tooltip
            val inner = cardWidth - scaled(RAIL_ACCENT + 2 * CARD_PAD + TOGGLE + INNER_GAP) - 4
            val headingRow =
                JPanel(BorderLayout(scaled(INNER_GAP), 0)).apply {
                    isOpaque = false
                    add(toggle ?: gutter(null), BorderLayout.WEST)
                    add(
                        JPanel(VerticalLayout(scaled(2))).apply {
                            isOpaque = false
                            val heading =
                                text(
                                    title,
                                    inner - if (icon != null) icon.iconWidth + scaled(4) else 0,
                                    (if (placeholder) italic(JBFont.label()) else font(JBFont.label().asBold())).forReviewName(),
                                    if (placeholder) help else null,
                                ).apply { isFocusable = false }
                            add(
                                if (icon == null) {
                                    heading
                                } else {
                                    JPanel(BorderLayout(scaled(4), 0)).apply {
                                        isOpaque = false
                                        add(JLabel(icon).apply { verticalAlignment = SwingConstants.TOP }, BorderLayout.WEST)
                                        add(heading, BorderLayout.CENTER)
                                    }
                                },
                            )
                            add(
                                JLabel(
                                    caption ?: if (files ==
                                        1
                                    ) {
                                        "1 file"
                                    } else {
                                        "$files files"
                                    },
                                ).apply {
                                    font = font(JBFont.small())
                                    foreground = help
                                },
                            )
                            levelLabel?.let { level ->
                                add(
                                    JLabel(level).apply {
                                        font = font(JBFont.small())
                                        foreground = help
                                    },
                                )
                            }
                            openDiff?.let { open -> add(ActionLink("View diff") { open() }.apply { font = font(JBFont.small()) }) }
                            summarize?.let(::add)
                            review?.let(::add)
                            badge?.let { add(badge(it, inner)) }
                        },
                        BorderLayout.CENTER,
                    )
                }
            add(headingRow, BorderLayout.NORTH)
            installHeading(headingRow, title, active, tooltip)
            // The fold control is named after the card it folds, since its own tip is the same on every card.
            toggle?.accessibleContext?.let { context -> context.accessibleName = "${context.accessibleName ?: toggle.toolTipText}: $title" }
            this.select = select
            installCardClick(this, select, tooltip)
        }

    private fun installCardClick(
        card: HierarchyCard,
        select: (() -> Unit)?,
        tooltip: String? = null,
    ) {
        if (select != null) card.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        val listener =
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) card.requestFocusInWindow(FocusEvent.Cause.MOUSE_EVENT)
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) select?.invoke()
                }
            }

        fun attach(component: Component) {
            if (component is javax.swing.AbstractButton || component is FoldGutter || component is InplaceButton) return
            component.addMouseListener(listener)
            if (tooltip != null && component is JComponent) component.toolTipText = tooltip
            if (component is Container) component.components.forEach(::attach)
        }
        attach(card)
    }

    /** Cards in a column are placed top to bottom; a branch spans the rows occupied by its children. */
    private inner class HierarchyCard(
        val identity: String,
        private val column: Int,
        val fold: FoldGutter? = null,
        open: (() -> Unit)? = null,
    ) : JPanel(stickyHeaders.layout()),
        HierarchyKeyTarget {
        private lateinit var heading: JComponent

        /** Enter folds a branch or opens a leaf; Space does too unless the card can be selected. */
        private val activate: (() -> Unit)? = fold?.toggle ?: open
        var select: (() -> Unit)? = null

        init {
            name = identity
            isFocusable = true
            columns.getOrPut(column) { mutableListOf() }.add(this)
            val focus =
                object : FocusAdapter() {
                    override fun focusGained(e: FocusEvent) {
                        val restored = consumeRestoredFocus(e.component)
                        if (!restored && e.cause != FocusEvent.Cause.MOUSE_EVENT) revealHeading()
                        repaint()
                    }

                    override fun focusLost(e: FocusEvent) = repaint()
                }
            addFocusListener(focus)
            fold?.addFocusListener(focus)
            // As parents, so a card can still have bindings of its own without changing the shared maps.
            getInputMap(WHEN_FOCUSED).parent = HierarchyKeys.inputs
            actionMap.parent = HierarchyKeys.actions
        }

        override fun handles(key: HierarchyKey): Boolean =
            when (key) {
                HierarchyKey.ACTIVATE -> activate != null
                HierarchyKey.SELECT -> (select ?: activate) != null
                else -> true
            }

        override fun handle(key: HierarchyKey) {
            when (key) {
                HierarchyKey.UP -> moveVertical(-1)
                HierarchyKey.DOWN -> moveVertical(1)
                HierarchyKey.LEFT -> if (fold?.collapsed == false) fold.toggle?.invoke() else parentCard()?.requestFocusInWindow()
                HierarchyKey.RIGHT ->
                    if (fold?.collapsed == true) {
                        fold.toggle?.invoke()
                    } else {
                        columns[column + 1]?.firstOrNull { it.y in y until (y + height) }?.requestFocusInWindow()
                    }
                HierarchyKey.HOME -> columns[column]?.firstOrNull()?.requestFocusInWindow()
                HierarchyKey.END -> columns[column]?.lastOrNull()?.requestFocusInWindow()
                HierarchyKey.ACTIVATE -> activate?.invoke()
                HierarchyKey.SELECT -> (select ?: activate)?.invoke()
                HierarchyKey.MENU -> componentPopupMenu?.show(this, heading.x, heading.y + heading.height)
            }
        }

        private fun moveVertical(delta: Int) {
            val cards = columns.getValue(column)
            cards.getOrNull(cards.indexOf(this) + delta)?.requestFocusInWindow()
        }

        fun parentCard() = columns[column - 1]?.firstOrNull { y in it.y until (it.y + it.height) }

        fun installHeading(
            heading: JComponent,
            title: String,
            selected: Boolean,
            tooltip: String,
        ) {
            this.heading = heading
            stickyHeaders.add(this, heading)
            accessibleContext?.let {
                it.accessibleName = title
                it.accessibleDescription = (if (selected) "Selected. " else "") + tooltip
            }
        }

        private fun revealHeading() {
            var part: JComponent = this
            var area = Rectangle(0, heading.y, width, heading.height.takeIf { it > 0 } ?: heading.preferredSize.height)
            // The editor page can scroll independently of the hierarchy's own viewport.
            while (!area.isEmpty) {
                part.scrollRectToVisible(area)
                val viewport = SwingUtilities.getAncestorOfClass(JViewport::class.java, part) as? JViewport ?: break
                val visible = SwingUtilities.convertRectangle(part, area, viewport).intersection(Rectangle(viewport.size))
                part = viewport.parent as? JComponent ?: break
                area = SwingUtilities.convertRectangle(viewport, visible, part)
            }
        }

        override fun paintChildren(g: Graphics) {
            super.paintChildren(g)
            if (!isFocusOwner) return
            val frame = g.create()
            val inset = scaled(2)
            val top = (heading.y - inset).coerceAtLeast(inset)
            val bottom = minOf(height - inset, heading.y + heading.height + inset)
            frame.color = JBUI.CurrentTheme.Focus.focusColor()
            for (line in 0 until inset) {
                frame.drawRect(inset + line, top + line, width - 2 * (inset + line) - 1, bottom - top - 2 * line)
            }
            frame.dispose()
        }
    }

    internal data class CardFocus(
        val path: List<String>,
        val onFoldControl: Boolean,
    )

    fun captureCardFocus(): CardFocus? {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        val card =
            when (owner) {
                is HierarchyCard -> owner
                is FoldGutter -> SwingUtilities.getAncestorOfClass(HierarchyCard::class.java, owner) as? HierarchyCard
                // A link or button of a card: the card takes over, since the control itself is rebuilt.
                else -> owner?.let { SwingUtilities.getAncestorOfClass(HierarchyCard::class.java, it) } as? HierarchyCard
            }?.takeIf { it.parent === this } ?: return null
        return CardFocus(generateSequence(card) { it.parentCard() }.map { it.identity }.toList(), owner === card.fold)
    }

    fun restoreCardFocus(focus: CardFocus) {
        val cards = columns.values.flatten()
        val card = focus.path.firstNotNullOfOrNull { key -> cards.firstOrNull { it.identity == key } } ?: cards.firstOrNull() ?: return
        val target = if (focus.onFoldControl && card.identity == focus.path.first()) card.fold ?: card else card
        requestRestoredFocus(target)
    }

    /** Folding hides a node's children to the right, so the arrows point along the hierarchy as in the article view. */
    protected fun toggle(
        name: String,
        collapsed: Boolean,
        showTip: String,
        foldTip: String,
        toggle: () -> Unit,
    ): JComponent =
        gutter(if (collapsed) "›" else "‹", collapsed, toggle).apply {
            this.name = name
            toolTipText = if (collapsed) showTip else foldTip
            // Reachable with Tab; Enter or Space folds or unfolds as a click does.
            onLeftClick { toggle() }
            accessibleContext?.accessibleName = toolTipText
        }

    /** The toggle's footprint; leaves reserve it too, so every title in a column starts at the same x. */
    private fun gutter(
        text: String?,
        collapsed: Boolean? = null,
        toggle: (() -> Unit)? = null,
    ): JLabel =
        FoldGutter(text, collapsed, toggle).apply {
            font = font(JBFont.label().biggerOn(4f).asBold())
            foreground = help
            horizontalAlignment = SwingConstants.CENTER
            verticalAlignment = SwingConstants.TOP
            preferredSize = Dimension(scaled(TOGGLE), preferredSize.height)
        }

    /**
     * A leaf: [title] calls [open]; the folder and the file's facts (or [details]) are dimmed beneath it, and the full path is in
     * the tooltip. The canvas button calls [showOnCanvas]; without it there is no button. Clicking elsewhere on the card calls
     * [select] when given. A part of a file gives its own [name], [tooltip], [icon] and [details].
     */
    protected fun fileCard(
        file: ReviewSource,
        title: String,
        family: String?,
        column: Int,
        active: Boolean,
        open: () -> Unit,
        showOnCanvas: (() -> Unit)?,
        mark: TraceMark? = null,
        badge: String? = null,
        select: (() -> Unit)? = null,
        name: String = "file:${file.path}",
        tooltip: String = file.path,
        icon: Icon? = null,
        details: List<String>? = null,
        levelLabel: String? = null,
        openWholeFile: (() -> Unit)? = null,
        review: JComponent? = null,
        summarize: ActionLink? = null,
    ): JComponent =
        HierarchyCard(name, column, open = open).apply {
            isOpaque = true
            background = matchBackground(mark) ?: tint(family, column)
            border = cardBorder(family, active, mark)
            if (mark != null) {
                installTraceDecorationReset(this) {
                    background = tint(family, column)
                    border = cardBorder(family, active)
                    repaint()
                }
            }
            toolTipText = tooltip
            val fileName = file.path.substringAfterLast('/')
            val headingRow = JPanel(BorderLayout(scaled(INNER_GAP), 0)).apply { isOpaque = false }
            headingRow.add(
                JLabel(icon ?: FileTypeManager.getInstance().getFileTypeByFileName(fileName).icon ?: AllIcons.FileTypes.Any_type).apply {
                    verticalAlignment = SwingConstants.TOP
                    preferredSize = Dimension(scaled(TOGGLE), preferredSize.height)
                },
                BorderLayout.WEST,
            )
            val shown = details ?: (listOfNotNull(file.path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }) + file.facts)
            val detailsLabel =
                JLabel(shown.joinToString(" · ")).apply {
                    font = font(JBFont.small())
                    foreground = help
                    toolTipText = tooltip
                    minimumSize = Dimension(0, preferredSize.height)
                }
            val center =
                JPanel(VerticalLayout(scaled(2))).apply {
                    isOpaque = false
                    add(
                        ActionLink(title) { open() }.apply {
                            font = font(JBFont.label()).forReviewName()
                            toolTipText = vocabulary.openTooltip(file.path)
                            minimumSize = Dimension(0, preferredSize.height)
                        },
                    )
                    add(detailsLabel)
                    levelLabel?.let { level ->
                        add(
                            JLabel(level).apply {
                                font = font(JBFont.small())
                                foreground = help
                            },
                        )
                    }
                    openWholeFile?.let { open -> add(ActionLink("Open file") { open() }.apply { font = font(JBFont.small()) }) }
                    summarize?.let(::add)
                    review?.let(::add)
                    badge?.let { add(badge(it, cardWidth - scaled(RAIL_ACCENT + 2 * CARD_PAD + TOGGLE + 2 * INNER_GAP + DIFF_BUTTON) - 4)) }
                }
            headingRow.add(center, BorderLayout.CENTER)
            val canvasText = vocabulary.showOnCanvas
            if (showOnCanvas != null && canvasText != null) {
                headingRow.add(
                    JPanel(BorderLayout()).apply {
                        isOpaque = false
                        add(
                            InplaceButton(
                                IconButton(canvasText, vocabulary.showOnCanvasIcon, vocabulary.showOnCanvasIcon),
                            ) { showOnCanvas() }
                                .apply {
                                    cursor = Cursor.getDefaultCursor()
                                    toolTipText = canvasText
                                },
                            BorderLayout.NORTH,
                        )
                    },
                    BorderLayout.EAST,
                )
            }
            add(headingRow, BorderLayout.NORTH)
            installHeading(headingRow, title, active, tooltip)
            this.select = select
            installCardClick(this, select)
        }

    /** A light wash of the family's hue that fades with depth, so a subsystem reads as one family. */
    private fun tint(
        family: String?,
        column: Int,
    ): Color {
        val base = UIUtil.getListBackground()
        return family?.let { ColorUtil.mix(base, ChangeTopicsPanel.accent(it), (0.16 - 0.03 * column).coerceAtLeast(0.05)) } ?: base
    }

    /** The short label of a match on its card; the query is in the status above the hierarchy. */
    protected fun matchBadge(
        match: SummaryMatch,
        trace: SummaryTrace,
    ): String = (if (match.identity == trace.best?.identity) "● Best match · " else "● Related · ") + levelsBelow(match)

    /** A match's badge under its title, in the outline's match color. */
    private fun badge(
        value: String,
        width: Int,
    ): JComponent {
        val label = text(value, width.coerceAtLeast(scaled(40)), font(JBFont.small()), TraceStyle.MATCH_TEXT).apply { name = "match" }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            add(label, BorderLayout.CENTER)
            preferredSize = label.preferredSize
            installTraceDecorationReset(this) {
                label.text = ""
                label.name = null
                label.toolTipText = null
            }
        }
    }

    private fun matchBackground(mark: TraceMark?): Color? =
        when (mark) {
            TraceMark.BEST -> TraceStyle.BEST_MATCH
            TraceMark.RELATED -> TraceStyle.RELATED
            else -> null
        }

    /** Every state keeps the same insets, so selecting or tracing never shifts the text. Selection outranks the trace. */
    private fun cardBorder(
        family: String?,
        active: Boolean,
        mark: TraceMark? = null,
    ): Border? {
        val line = if (active || mark != null) 2 else 1
        return JBUI.Borders.compound(
            MatteBorder(
                line,
                line,
                line,
                line,
                when {
                    active -> JBUI.CurrentTheme.Focus.focusColor()
                    mark != null -> TraceStyle.PATH
                    else -> JBColor.border()
                },
            ),
            MatteBorder(0, scaled(RAIL_ACCENT), 0, 0, family?.let(ChangeTopicsPanel::accent) ?: JBColor.border()),
            pixelBorder(scaled(CARD_PAD) + 2 - line, scaled(CARD_PAD) + 2 - line, scaled(CARD_PAD) + 2 - line, scaled(CARD_PAD) + 2 - line),
        )
    }

    protected fun italic(base: Font) = font(base).deriveFont(font(base).style or Font.ITALIC)

    protected fun text(
        value: String,
        width: Int,
        font: Font,
        color: Color?,
    ): JTextArea =
        WrappedText(value, width).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = null
            this.font = font
            color?.let { foreground = it }
        }

    companion object {
        const val MIN_CARD_WIDTH = 140

        /** Wide enough for most file names; a longer one is clipped (its full path is in the tooltip) rather than widening every column. */
        const val MAX_CARD_WIDTH = 380
        const val CARD_WIDTH = 240
        const val SUMMARY_WIDTH = 546
        const val MIN_SUMMARY_WIDTH = 312
        const val SUMMARY_FONT_SCALE = 1.15f
        const val COLUMN_GAP = 8
        const val ROW_GAP = 6
        const val RAIL_ACCENT = 4
        const val CARD_PAD = 5
        const val TOGGLE = 18
        const val INNER_GAP = 6
        const val DIFF_BUTTON = 22
        const val NOTE_INSET = 4
        const val FOLDED_NAMES = 3

        /** The rows a hierarchy places before it offers to show more. */
        const val MAX_ROWS = HIERARCHY_PAGE_ROWS

        /** Unscaled width that fits [depth] branch columns, the leaf column and a readable summary. */
        fun defaultWidth(depth: Int): Int {
            val columns = maxOf(depth, 1) + 1
            return columns * (CARD_WIDTH + COLUMN_GAP) + SUMMARY_WIDTH
        }
    }
}

/** What a key does on a focused hierarchy card. */
private enum class HierarchyKey(
    vararg val strokes: String,
) {
    UP("UP", "KP_UP"),
    DOWN("DOWN", "KP_DOWN"),
    LEFT("LEFT", "KP_LEFT"),
    RIGHT("RIGHT", "KP_RIGHT"),
    HOME("HOME"),
    END("END"),
    ACTIVATE("ENTER"),
    SELECT("SPACE"),
    MENU("shift F10", "CONTEXT_MENU"),
}

private interface HierarchyKeyTarget {
    /** Whether [key] does anything here; if not, the key stays unhandled and goes on to the card's ancestors. */
    fun handles(key: HierarchyKey): Boolean

    fun handle(key: HierarchyKey)
}

/** The key bindings of every hierarchy card: one set for all, which finds the card in the event. */
private object HierarchyKeys {
    val inputs = InputMap()
    val actions = ActionMap()

    init {
        for (key in HierarchyKey.entries) {
            for (stroke in key.strokes) inputs.put(KeyStroke.getKeyStroke(stroke), key)
            actions.put(
                key,
                object : AbstractAction() {
                    override fun accept(sender: Any?): Boolean = (sender as? HierarchyKeyTarget)?.handles(key) == true

                    override fun actionPerformed(e: ActionEvent) {
                        (e.source as? HierarchyKeyTarget)?.handle(key)
                    }
                },
            )
        }
    }
}

/**
 * The gutter of a branch card. A fold control ([collapsed] known) announces itself as a toggle button that is expanded or
 * collapsed; a plain gutter that only reserves the toggle's footprint is announced as a label.
 */
private class FoldGutter(
    text: String?,
    val collapsed: Boolean?,
    val toggle: (() -> Unit)?,
) : JLabel(text) {
    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext =
                object : AccessibleJLabel() {
                    override fun getAccessibleRole(): AccessibleRole =
                        if (collapsed ==
                            null
                        ) {
                            super.getAccessibleRole()
                        } else {
                            AccessibleRole.TOGGLE_BUTTON
                        }

                    override fun getAccessibleStateSet(): AccessibleStateSet =
                        super.getAccessibleStateSet().apply {
                            if (collapsed != null) add(if (collapsed) AccessibleState.COLLAPSED else AccessibleState.EXPANDED)
                        }

                    override fun getAccessibleDescription(): String? =
                        super.getAccessibleDescription() ?: collapsed?.let { if (it) "Collapsed" else "Expanded" }
                }
        }
        return accessibleContext
    }
}
