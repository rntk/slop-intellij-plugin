package dev.insight.diff.walk.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.WalkStepKind
import dev.insight.diff.walk.Walkthrough
import dev.insight.ui.accessibleAs
import dev.insight.ui.installContextKeys
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel

/**
 * The page's steps with their hunks folded under them, and the filter above them. Which steps are unfolded and which row is
 * selected live here and survive a [refresh]; what a row does when clicked is left to [activate], and its hunk's Context to
 * [showMenu] and [showPicker].
 */
internal class WalkStepList(
    private val walkthrough: () -> Walkthrough,
    /** The hunks and steps the canvas shows a card for. */
    private val onCanvas: () -> Set<String>,
    private val activate: (WalkListRow) -> Unit,
    private val showMenu: (owner: Component, at: Point, row: WalkListRow) -> Unit,
    private val showPicker: (hunk: WalkHunk, at: RelativePoint) -> Unit,
    private val isViewed: (WalkHunk) -> Boolean = { false },
    private val viewedFilter: () -> WalkViewedFilter = { WalkViewedFilter.ALL },
    /** Marks a row's changes viewed or not: a step's all, a hunk's own, or its whole file's. */
    private val toggleViewed: (row: WalkListRow, wholeFile: Boolean) -> Unit = { _, _ -> },
) : JPanel(BorderLayout()) {
    private val expanded = HashSet<String>()
    internal val filter =
        ComboBox(WalkListFilter.entries.toTypedArray()).apply {
            name = "walkthrough-filter"
            toolTipText = "Show every step, the changes not on the canvas yet, or the changes of one status"
            addActionListener { refresh() }
        }
    private val listModel = DefaultListModel<WalkListRow>()
    internal val list =
        JBList(listModel).apply {
            name = "walkthrough-steps"
            accessibleAs("Walkthrough steps")
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = RowRenderer()
            emptyText.text = "No changes match"
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (!UIUtil.isActionClick(e, MouseEvent.MOUSE_CLICKED)) return
                        val index =
                            locationToIndex(e.point).takeIf { it >= 0 && getCellBounds(it, it)?.contains(e.point) == true } ?: return
                        activate(listModel[index])
                    }

                    override fun mousePressed(e: MouseEvent) = popup(e)

                    override fun mouseReleased(e: MouseEvent) = popup(e)

                    private fun popup(e: MouseEvent) {
                        if (!e.isPopupTrigger) return
                        val index =
                            locationToIndex(e.point).takeIf { it >= 0 && getCellBounds(it, it)?.contains(e.point) == true } ?: return
                        selectedIndex = index
                        showMenu(this@apply, e.point, listModel[index])
                        e.consume()
                    }
                },
            )
        }

    init {
        installContextKeys(
            list,
            focusedBounds = { list.selectedIndex.takeIf { it >= 0 }?.let { list.getCellBounds(it, it) } },
            showMenu = { at -> contextOfSelectedRow(at, viaMenu = true) },
            showPicker = { at -> contextOfSelectedRow(at, viaMenu = false) },
        )

        fun bindList(
            key: Int,
            id: String,
            action: () -> Unit,
        ) {
            list.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            list.actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: java.awt.event.ActionEvent) = action()
                },
            )
        }
        bindList(KeyEvent.VK_ENTER, "walkthrough-list-activate-enter") { list.selectedValue?.let(activate) }
        bindList(KeyEvent.VK_SPACE, "walkthrough-list-activate-space") { list.selectedValue?.let(activate) }
        bindList(KeyEvent.VK_LEFT, "walkthrough-list-collapse") {
            val row = list.selectedValue as? WalkListRow.Group ?: return@bindList
            if (row.expanded) activate(row)
        }
        bindList(KeyEvent.VK_RIGHT, "walkthrough-list-expand") {
            val row = list.selectedValue as? WalkListRow.Group ?: return@bindList
            if (!row.expanded) activate(row)
        }
        for ((stroke, wholeFile) in listOf("typed v" to false, "typed V" to true)) {
            val id = "walkthrough-list-viewed-$wholeFile"
            list.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(stroke), id)
            list.actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: java.awt.event.ActionEvent?) {
                        list.selectedValue?.let { toggleViewed(it, wholeFile) }
                    }
                },
            )
        }
        add(
            JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(4)
                add(JLabel("Show: ").apply { labelFor = filter }, BorderLayout.WEST)
                add(filter, BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(list), BorderLayout.CENTER)
    }

    /** Folds [row]'s hunks in or out; the list shows it on the next [refresh]. */
    fun toggle(row: WalkListRow.Group) {
        if (!expanded.add(row.id)) expanded.remove(row.id)
    }

    fun collapseAll() = expanded.clear()

    /** Drops the unfolded state of steps the walkthrough no longer has. */
    fun forgetMissing() {
        expanded.retainAll(walkthrough().steps.mapTo(HashSet()) { it.id } + WALK_PENDING_GROUP)
    }

    /** Cards came or went, which only the "not on the canvas" list shows. */
    fun boardChanged() {
        if (filter.selectedItem == WalkListFilter.NOT_ON_CANVAS) refresh()
    }

    /** Lists the walkthrough's rows, keeping the selected one selected while it is still listed. */
    fun refresh() {
        val selected = list.selectedValue
        val selectedIndex = list.selectedIndex
        val rows =
            walkListRows(
                walkthrough(),
                filter.selectedItem as? WalkListFilter ?: WalkListFilter.ALL,
                expanded,
                onCanvas(),
                isViewed,
                viewedFilter(),
            )
        if (rows == (0 until listModel.size()).map(listModel::get)) return
        listModel.clear()
        listModel.addAll(rows)
        val keep = rows.indexOfFirst { sameRow(it, selected) }
        // A row the viewed filter took away leaves the selection to the one that moved up into its place.
        list.selectedIndex = if (keep >= 0 || selected == null) keep else selectedIndex.coerceAtMost(rows.lastIndex)
    }

    private fun sameRow(
        a: WalkListRow,
        b: WalkListRow?,
    ): Boolean =
        when {
            a is WalkListRow.Group && b is WalkListRow.Group -> a.id == b.id
            a is WalkListRow.Hunk && b is WalkListRow.Hunk -> a.hunk.id == b.hunk.id && a.group == b.group
            else -> false
        }

    /** The rows the list shows now; for tests. */
    internal fun rows(): List<WalkListRow> = (0 until listModel.size()).map(listModel::get)

    /** The hunk a list row stands for: a hunk's own, or the root hunk of a step's group; none for the pending group. */
    internal fun hunkOfRow(row: WalkListRow): WalkHunk? =
        when (row) {
            is WalkListRow.Hunk -> row.hunk
            is WalkListRow.Group -> row.step?.let { walkthrough().hunk(it.rootHunk) }
        }

    private fun contextOfSelectedRow(
        at: RelativePoint,
        viaMenu: Boolean,
    ) {
        val row = list.selectedValue ?: return
        if (viaMenu) showMenu(at.component, at.point, row) else hunkOfRow(row)?.let { showPicker(it, at) }
    }
}

private class RowRenderer : ColoredListCellRenderer<WalkListRow>() {
    override fun customizeCellRenderer(
        list: JList<out WalkListRow>,
        value: WalkListRow?,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ) {
        when (value) {
            is WalkListRow.Group -> {
                icon =
                    when {
                        value.kind == WalkStepKind.UNLINKED -> AllIcons.General.Warning
                        value.expanded -> AllIcons.General.ArrowDown
                        else -> AllIcons.General.ArrowRight
                    }
                val flagged = value.flagged
                append(
                    value.title,
                    if (flagged) {
                        SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, WalkCanvas.statusColor(HunkStatus.UNLINKED))
                    } else {
                        SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                    },
                )
                append("  ${value.countText}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (value.viewed > 0) {
                    append(
                        if (value.allViewed) "  ✓ viewed" else "  ${walkViewedText(value.viewed, value.total)}",
                        SimpleTextAttributes.GRAYED_ATTRIBUTES,
                    )
                }
                append("  ${value.badge}", SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, badgeColor(value.kind)))
                toolTipText = value.step?.let { "${it.id}: ${it.title}" } ?: "Changes the assistant has not put in a step yet"
            }
            is WalkListRow.Hunk -> {
                ipad = JBUI.insetsLeft(22)
                icon = null
                val hunk = value.hunk
                append(
                    if (value.onCanvas) "◆ " else "◇ ",
                    SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, WalkCanvas.statusColor(value.status)),
                )
                append(
                    walkHunkName(hunk),
                    when {
                        value.viewed -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                        value.root -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                        else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
                    },
                )
                if (value.viewed) append(" ✓", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append("  ${walkHunkPlace(hunk)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append(
                    "  ${walkStatusLabel(value.status)}",
                    SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, WalkCanvas.statusColor(value.status)),
                )
                toolTipText =
                    "${walkHunkTitle(hunk)} · ${walkStatusTooltip(value.status)}" + if (value.onCanvas) " · on the canvas" else ""
            }
            null -> {}
        }
    }

    private fun badgeColor(kind: WalkStepKind?) =
        when (kind) {
            WalkStepKind.CHAIN -> WalkCanvas.statusColor(HunkStatus.LINKED)
            WalkStepKind.STANDALONE -> WalkCanvas.statusColor(HunkStatus.STANDALONE)
            WalkStepKind.UNLINKED -> WalkCanvas.statusColor(HunkStatus.UNLINKED)
            null -> WalkCanvas.statusColor(HunkStatus.PENDING)
        }
}
