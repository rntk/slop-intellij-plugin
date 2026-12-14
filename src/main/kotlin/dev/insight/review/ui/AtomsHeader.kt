package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.review.AtomGrouping
import dev.insight.ui.zoomScaled
import java.awt.BorderLayout
import java.awt.Cursor
import javax.swing.JLabel
import javax.swing.JPanel

/** The controls and run status above the Atoms document. */
internal class AtomsHeader(
    content: AtomsContent,
    document: AtomsPanel,
    view: AtomsReadingState,
    actions: AtomsCanvasActions,
    refresh: () -> Unit,
    toggleChat: () -> Unit,
    onRun: () -> Unit,
) {
    val component: JPanel
    private val status: JLabel
    private val button: PillButton
    private val chatToggle: PillButton?
    private val generateAtomTopics =
        PillButton(
            InsightBundle.message("atoms.topics.generate"),
            "atoms-generate-unit-topics",
            InsightBundle.message("atoms.topics.generate.tooltip"),
        ).apply {
            font = JBFont.small()
            addActionListener { actions.toggleAtomTopics() }
        }
    private var fileGeneration = content.fileGeneration
    private val generateTopics =
        fileGenerationButton("atoms-generate-topics", "atoms.header.generate.topics") { fileGeneration?.topics }
    private val generateSummaries =
        fileGenerationButton("atoms-generate-file-summaries", "atoms.header.generate.file.summaries") { fileGeneration?.summaries }

    private fun fileGenerationButton(
        name: String,
        key: String,
        action: () -> AtomsFileGeneration.Action?,
    ): PillButton =
        PillButton(InsightBundle.message(key), name, InsightBundle.message("$key.tooltip")).apply {
            font = JBFont.small()
            isVisible = action() != null
            isEnabled = action()?.enabled == true
            addActionListener { action()?.takeIf { it.enabled }?.run?.invoke() }
        }

    init {
        val smallFont = JBFont.small()
        status =
            JLabel(statusText(content)).apply {
                name = "atoms-status"
                font = smallFont
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = InsightBundle.message("atoms.header.tooltip")
            }
        button =
            PillButton(buttonText(content), "atoms-generate", buttonTooltip(content), primary = true).apply {
                font = smallFont
                isEnabled = content.running || content.canRun
                addActionListener { onRun() }
            }
        val groupings = content.groupings
        val choices =
            listOf(
                PillComboBox(
                    groupings.map { it.label },
                    name = "atoms-grouping",
                    prefix = InsightBundle.message("atoms.header.by"),
                    tooltip = InsightBundle.message("atoms.header.grouping.tooltip"),
                ).apply {
                    font = smallFont
                    selectedIndex = groupings.indexOf(content.grouping).coerceAtLeast(0)
                    addActionListener { groupings.getOrNull(selectedIndex)?.let(actions.chooseGrouping) }
                },
            )
        val whole =
            content.scope?.label?.let {
                PillButton(
                    InsightBundle.message("atoms.header.whole"),
                    "atoms-whole-review",
                    InsightBundle.message("atoms.header.whole.tooltip", it),
                ).apply {
                    font = smallFont
                    addActionListener { actions.showWholeReview() }
                }
            }
        val filter =
            PillCheckBox(
                InsightBundle.message("atoms.only.unviewed"),
                "atoms-only-unviewed",
                InsightBundle.message("atoms.only.unviewed.tooltip"),
                view.showOnlyUnviewed,
            ).apply {
                font = smallFont
                addActionListener {
                    view.showOnlyUnviewed = isSelected
                    if (isSelected) {
                        // Viewed rows fold away in place first; the page is rebuilt without them once they are gone.
                        if (!document.hideViewed()) refresh()
                    } else {
                        view.revealViewed = document.animatesNow()
                        refresh()
                    }
                }
            }
        chatToggle =
            actions.chats?.let {
                PillButton(
                    InsightBundle.message("atoms.chat"),
                    "atoms-chat",
                    InsightBundle.message("atoms.chat.tooltip"),
                    icon = AllIcons.Toolwindows.ToolWindowMessages,
                ).apply {
                    font = smallFont
                    addActionListener { toggleChat() }
                }
            }
        val close =
            InplaceButton(IconButton(InsightBundle.message("atoms.header.remove"), AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) {
                actions.remove()
            }.apply { cursor = Cursor.getDefaultCursor() }
        component =
            JPanel(BorderLayout(zoomScaled(8, 1.0), 0)).apply {
                name = "atoms-controls"
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 12, 6, 8))
                add(
                    pillToolbarRow(
                        listOf(document.controls()),
                        choices + listOfNotNull(whole, filter),
                        listOfNotNull(chatToggle),
                        listOf(generateTopics, generateSummaries, generateAtomTopics, button, close),
                    ),
                    BorderLayout.WEST,
                )
                add(
                    JPanel(VerticalLayout(zoomScaled(2, 1.0))).apply {
                        isOpaque = false
                        add(status)
                        groupingHint(content)?.let { hint ->
                            add(
                                JLabel(hint).apply {
                                    name = "atoms-grouping-hint"
                                    font = smallFont.deriveFont(java.awt.Font.ITALIC)
                                    foreground = UIUtil.getContextHelpForeground()
                                },
                            )
                        }
                    },
                    BorderLayout.CENTER,
                )
            }
        updateStatus(content)
    }

    fun updateStatus(content: AtomsContent) {
        fileGeneration = content.fileGeneration
        generateTopics.isVisible = fileGeneration?.topics != null
        generateTopics.isEnabled = fileGeneration?.topics?.enabled == true
        generateSummaries.isVisible = fileGeneration?.summaries != null
        generateSummaries.isEnabled = fileGeneration?.summaries?.enabled == true
        generateAtomTopics.isVisible = content.atomTopicsRunning || content.summaries?.units?.isNotEmpty() == true
        generateAtomTopics.isEnabled = content.atomTopicsRunning || content.canGenerateAtomTopics
        val topicAction = if (content.atomTopicsRunning) "atoms.topics.stop" else "atoms.topics.generate"
        generateAtomTopics.text = InsightBundle.message(topicAction)
        generateAtomTopics.toolTipText = InsightBundle.message("$topicAction.tooltip")
        status.text = statusText(content)
        button.apply {
            text = buttonText(content)
            toolTipText = buttonTooltip(content)
            isEnabled = content.running || content.canRun
        }
    }

    fun showChatOpen(open: Boolean) {
        chatToggle?.primary = open
    }

    internal companion object {
        fun statusText(content: AtomsContent): String {
            val summaries = content.summaries
            val counts =
                when {
                    summaries == null -> InsightBundle.message("atoms.header.not.summarized")
                    else ->
                        InsightBundle.message(
                            if (summaries.total ==
                                1
                            ) {
                                "atoms.header.summarized.one"
                            } else {
                                "atoms.header.summarized.many"
                            },
                            summaries.count.toString(),
                            summaries.total.toString(),
                        )
                }
            return listOfNotNull(
                InsightBundle.message("atoms.header.title"),
                content.scope?.label,
                InsightBundle.message(
                    if (content.files.size ==
                        1
                    ) {
                        "atoms.file.count.one"
                    } else {
                        "atoms.file.count.many"
                    },
                    content.files.size.toString(),
                ),
                counts,
                content.progress,
                content.message,
                content.atomTopicsStatus,
            ).joinToString(" · ")
        }

        fun buttonText(content: AtomsContent): String =
            when {
                content.running -> InsightBundle.message("atoms.header.stop")
                content.summaries == null -> InsightBundle.message("atoms.header.generate")
                content.complete -> InsightBundle.message("atoms.header.regenerate")
                else -> InsightBundle.message("atoms.header.continue")
            }

        private fun buttonTooltip(content: AtomsContent): String =
            when {
                content.running -> InsightBundle.message("atoms.header.stop.tooltip")
                content.complete -> InsightBundle.message("atoms.header.regenerate.tooltip")
                content.summaries != null -> InsightBundle.message("atoms.header.continue.tooltip")
                else -> InsightBundle.message("atoms.header.generate.tooltip")
            }

        /** Why the rail is empty and how to fill it; null once the chosen outline has labels. */
        private fun groupingHint(content: AtomsContent): String? =
            when {
                content.grouping == AtomGrouping.ATOM_TOPICS ->
                    InsightBundle
                        .message("atoms.topics.hint")
                        .takeIf {
                            content.summaries
                                ?.units
                                .orEmpty()
                                .none { it.key in content.atomTopics }
                        }
                content.topics.labels.isNotEmpty() -> null
                content.groupingChoice ->
                    InsightBundle.message("atoms.header.grouping.hint", content.grouping.label.lowercase(), content.grouping.label)
                else -> InsightBundle.message("atoms.header.topics.hint")
            }
    }
}
