package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.ui.accessibleAs
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import javax.swing.DefaultListModel
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants

/**
 * Compact rounded-card section placed above the Start button on the Start page showing the commits included
 * in the picked Git comparison, commit message comments, and direction warnings with an optional swap action.
 */
internal class ComparisonCommitsPanel(
    private val onSwap: () -> Unit = {},
) : JPanel(BorderLayout(0, JBUI.scale(6))) {
    private val titleLabel =
        JLabel("Included commits").apply {
            font = JBFont.label().asBold()
        }
    private val countLabel =
        JLabel().apply {
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }
    private val rangeLabel =
        JLabel().apply {
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
            isVisible = false
            putClientProperty("html.disable", true)
        }

    private val bannerIcon = JLabel().apply { verticalAlignment = SwingConstants.TOP }
    private val bannerText =
        JBTextArea().apply {
            isEditable = false
            isFocusable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = null
            font = JBFont.small()
        }
    private val swapLink =
        ActionLink("Swap Base & Target") { onSwap() }.apply {
            name = "diff-commits-swap"
            font = JBFont.small()
            isVisible = false
        }
    private val bannerPanel =
        JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(2))).apply {
            isOpaque = false
            isVisible = false
            border = JBUI.Borders.empty(2, 0, 2, 0)
            add(bannerIcon, BorderLayout.WEST)
            add(
                JPanel(VerticalLayout(JBUI.scale(2))).apply {
                    isOpaque = false
                    add(bannerText)
                    add(
                        JPanel(HorizontalLayout(0)).apply {
                            isOpaque = false
                            add(swapLink)
                        },
                    )
                },
                BorderLayout.CENTER,
            )
        }

    private val listModel = DefaultListModel<ComparisonCommitRow>()
    private val commitList =
        object : JBList<ComparisonCommitRow>(listModel) {
            override fun getScrollableTracksViewportWidth(): Boolean = true
        }.apply {
            name = "diff-commits-list"
            accessibleAs("Included commits")
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            visibleRowCount = -1
            isOpaque = false
            cellRenderer = CommitRowRenderer()
        }
    private val listScroll =
        object : JBScrollPane(
            commitList,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
            JScrollPane.HORIZONTAL_SCROLLBAR_NEVER,
        ) {
            override fun getPreferredSize(): Dimension {
                val base = super.getPreferredSize()
                val rowsHeight = commitList.preferredSize.height
                val height = minOf(maxOf(rowsHeight, JBUI.scale(MIN_LIST_HEIGHT)), JBUI.scale(MAX_LIST_HEIGHT))
                return Dimension(base.width, height)
            }
        }.apply {
            border = JBUI.Borders.empty()
            viewport.isOpaque = false
            isOpaque = false
            isVisible = false
        }

    private val detailText =
        JBTextArea().apply {
            isEditable = false
            isFocusable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = null
            font = JBFont.small()
            foreground = UIUtil.getLabelForeground()
        }
    private val detailScroll =
        object : JBScrollPane(
            detailText,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
            JScrollPane.HORIZONTAL_SCROLLBAR_NEVER,
        ) {
            override fun getPreferredSize(): Dimension {
                val base = super.getPreferredSize()
                val height = minOf(base.height, JBUI.scale(MAX_DETAIL_HEIGHT))
                return Dimension(base.width, height)
            }
        }.apply {
            border = JBUI.Borders.customLineTop(JBColor.border())
            viewport.isOpaque = false
            isOpaque = false
            isVisible = false
        }

    private val footerLabel =
        JBTextArea().apply {
            isEditable = false
            isFocusable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = null
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
            isVisible = false
        }

    init {
        name = "diff-comparison-commits"
        accessibleAs("Included commits")
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty(8, 10, 8, 10)

        val header =
            JPanel(VerticalLayout(JBUI.scale(2))).apply {
                isOpaque = false
                add(
                    JPanel(HorizontalLayout(JBUI.scale(8), SwingConstants.CENTER)).apply {
                        isOpaque = false
                        add(titleLabel)
                        add(countLabel)
                    },
                )
                add(rangeLabel)
            }
        val body =
            JPanel(VerticalLayout(JBUI.scale(4))).apply {
                isOpaque = false
                add(bannerPanel)
                add(listScroll)
                add(detailScroll)
                add(footerLabel)
            }
        add(header, BorderLayout.NORTH)
        add(body, BorderLayout.CENTER)

        commitList.addListSelectionListener { updateSelectedDetail() }
    }

    fun render(presentation: ComparisonCommitsPresentation) {
        isVisible = presentation.visible
        titleLabel.text = presentation.headerTitle
        countLabel.text = presentation.countBadge

        rangeLabel.text = presentation.rangeSummary
        rangeLabel.toolTipText = presentation.rangeSummary.takeIf { it.isNotBlank() }
        rangeLabel.isVisible = presentation.rangeSummary.isNotBlank()

        val banner = presentation.warningBanner ?: presentation.tip
        val isWarning = presentation.warningBanner != null
        bannerPanel.isVisible = banner != null
        if (banner != null) {
            bannerIcon.icon = if (isWarning) AllIcons.General.Warning else AllIcons.General.Information
            bannerText.text = banner
            bannerText.foreground = if (isWarning) WARNING_FOREGROUND else UIUtil.getContextHelpForeground()
            swapLink.isVisible = presentation.canSwap
        } else {
            bannerText.text = ""
            swapLink.isVisible = false
        }

        val rowsUnchanged =
            listModel.size == presentation.rows.size &&
                presentation.rows.indices.all { listModel.getElementAt(it) == presentation.rows[it] }
        if (!rowsUnchanged) {
            val previousHash = commitList.selectedValue?.commit?.hash
            listModel.clear()
            for (row in presentation.rows) {
                listModel.addElement(row)
            }
            listScroll.isVisible = presentation.rows.isNotEmpty()
            if (previousHash != null) {
                val idx = presentation.rows.indexOfFirst { it.commit.hash == previousHash }
                if (idx >= 0) commitList.selectedIndex = idx else commitList.clearSelection()
            } else {
                commitList.clearSelection()
            }
            updateSelectedDetail()
        }

        footerLabel.text = presentation.footerNote.orEmpty()
        footerLabel.isVisible = presentation.footerNote != null

        revalidate()
        repaint()
    }

    private fun updateSelectedDetail() {
        val selected = commitList.selectedValue?.commit
        val showDetail =
            selected != null &&
                (selected.body.isNotBlank() || selected.subject.length > LONG_SUBJECT_THRESHOLD)
        if (showDetail) {
            detailText.text =
                if (selected.body.isNotBlank()) {
                    "${selected.subject}\n\n${selected.body}"
                } else {
                    selected.subject
                }
            detailText.caretPosition = 0
            detailScroll.isVisible = true
        } else {
            detailText.text = ""
            detailScroll.isVisible = false
        }
        revalidate()
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val arc = JBUI.scale(12).toFloat()
            g2.color = CARD_BACKGROUND
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
            g2.color = JBColor.border()
            g2.stroke = BasicStroke(1f)
            g2.draw(RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
        } finally {
            g2.dispose()
        }
    }

    private class CommitRowRenderer : ListCellRenderer<ComparisonCommitRow> {
        private val panel =
            JPanel(VerticalLayout(JBUI.scale(1))).apply {
                border = JBUI.Borders.empty(3, 4)
            }
        private val topLine =
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
            }
        private val leftGroup =
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
            }
        private val prefixGroup =
            JPanel(HorizontalLayout(JBUI.scale(4), SwingConstants.CENTER)).apply {
                isOpaque = false
            }
        private val reversedBadge =
            JLabel("−").apply {
                font = JBFont.small().asBold()
                foreground = WARNING_FOREGROUND
                isVisible = false
            }
        private val hashLabel =
            JLabel().apply {
                font = JBFont.create(Font(Font.MONOSPACED, Font.PLAIN, JBFont.small().size))
                foreground = UIUtil.getContextHelpForeground()
                putClientProperty("html.disable", true)
            }
        private val subjectLabel =
            JLabel().apply {
                font = JBFont.label()
                putClientProperty("html.disable", true)
            }
        private val metaLabel =
            JLabel().apply {
                font = JBFont.small()
                foreground = UIUtil.getContextHelpForeground()
                horizontalAlignment = SwingConstants.RIGHT
                putClientProperty("html.disable", true)
            }
        private val bodyPreviewLabel =
            JLabel().apply {
                font = JBFont.small()
                foreground = UIUtil.getContextHelpForeground()
                border = JBUI.Borders.emptyLeft(12)
                isVisible = false
                putClientProperty("html.disable", true)
            }

        init {
            prefixGroup.add(reversedBadge)
            prefixGroup.add(hashLabel)
            leftGroup.add(prefixGroup, BorderLayout.WEST)
            leftGroup.add(subjectLabel, BorderLayout.CENTER)
            topLine.add(leftGroup, BorderLayout.CENTER)
            topLine.add(metaLabel, BorderLayout.EAST)
            panel.add(topLine)
            panel.add(bodyPreviewLabel)
        }

        override fun getListCellRendererComponent(
            list: JList<out ComparisonCommitRow>,
            value: ComparisonCommitRow,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component {
            val commit = value.commit
            reversedBadge.isVisible = value.reversed
            hashLabel.text = commit.shortHash
            subjectLabel.text = commit.subject
            val metaParts = listOfNotNull(commit.author.takeIf { it.isNotBlank() }, value.relativeTime.takeIf { it.isNotBlank() })
            metaLabel.text = metaParts.joinToString(" · ")
            val preview = value.bodyPreview
            bodyPreviewLabel.text = preview.orEmpty()
            bodyPreviewLabel.isVisible = preview != null

            if (isSelected) {
                panel.isOpaque = true
                panel.background = list.selectionBackground
                val selFg = list.selectionForeground
                subjectLabel.foreground = selFg
                hashLabel.foreground = selFg
                metaLabel.foreground = selFg
                bodyPreviewLabel.foreground = selFg
                reversedBadge.foreground = selFg
            } else {
                panel.isOpaque = false
                subjectLabel.foreground = if (value.reversed) WARNING_FOREGROUND else list.foreground
                hashLabel.foreground = UIUtil.getContextHelpForeground()
                metaLabel.foreground = UIUtil.getContextHelpForeground()
                bodyPreviewLabel.foreground = UIUtil.getContextHelpForeground()
                reversedBadge.foreground = WARNING_FOREGROUND
            }

            panel.toolTipText = value.tooltipHtml
            return panel
        }
    }

    private companion object {
        val CARD_BACKGROUND: Color = JBColor.namedColor("ReviewTile.background", JBColor(0xFFFFFF, 0x313438))
        val WARNING_FOREGROUND: Color = JBColor.namedColor("Label.warningForeground", JBColor(0x9A6700, 0xE0B85C))
        const val MIN_LIST_HEIGHT = 28
        const val MAX_LIST_HEIGHT = 170
        const val MAX_DETAIL_HEIGHT = 72
        const val LONG_SUBJECT_THRESHOLD = 60
    }
}
