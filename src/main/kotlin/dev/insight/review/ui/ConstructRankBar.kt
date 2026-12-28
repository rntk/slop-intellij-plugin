package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.JToggleButton

/**
 * The controls of the rank filter: the filter-bar toggle and the editor it opens under the filter bar, with the question,
 * threshold, and progress. What gets ranked is up to the callbacks.
 */
internal class ConstructRankBar(
    /** Enter in the question field, or the Rank/Stop button. */
    rankOrStop: () -> Unit,
    clearRank: () -> Unit,
    thresholdChanged: () -> Unit,
    /** The editor was opened or closed. */
    relayout: () -> Unit,
) {
    val questionField =
        JBTextField().apply {
            name = "constructs-question"
            emptyText.text = "Yes/no question, e.g. Is the caught exception ignored?"
            toolTipText = "Scored once per occurrence; only occurrences likely to be a yes stay in every tab"
            addActionListener { rankOrStop() }
        }

    val rankButton =
        JButton("Rank").apply {
            name = "constructs-rank"
            toolTipText = "Score every occurrence in the current filters against the question"
            addActionListener { rankOrStop() }
        }

    val clearRankButton =
        JButton("Clear", AllIcons.Actions.Close).apply {
            name = "constructs-rank-clear"
            toolTipText = "Stop filtering by the question; scores stay cached if you rank with it again"
            isEnabled = false
            addActionListener { clearRank() }
        }

    val thresholdSlider =
        JSlider(0, 100, DEFAULT_THRESHOLD).apply {
            name = "constructs-threshold"
            toolTipText = "Keep occurrences whose probability of a yes is at least this value"
            addChangeListener {
                thresholdLabel.text = "≥ $value%"
                thresholdChanged()
            }
        }

    private val thresholdPanel = ThresholdSliderPanel(thresholdSlider)

    private val thresholdLabel =
        JBLabel("≥ $DEFAULT_THRESHOLD%").apply {
            name = "constructs-threshold-label"
            preferredSize = Dimension(JBUI.scale(44), preferredSize.height)
        }

    val statusLabel =
        JBLabel().apply {
            name = "constructs-ranking-status"
            foreground = UIUtil.getContextHelpForeground()
            setAllowAutoWrapping(true)
            setCopyable(true)
        }

    /** Inline rank editor under the filter bar: question, threshold, and progress. */
    val panel: JPanel by lazy { buildPanel() }

    val toggleButton =
        JToggleButton(rankButtonText(null, DEFAULT_THRESHOLD), AllIcons.Actions.Find).apply {
            name = "constructs-rank-toggle"
            toolTipText = "Filter by a yes/no question: the LLM scores each occurrence and every tab keeps the likely yeses"
            addActionListener {
                panel.isVisible = isSelected
                relayout()
                if (isSelected) questionField.requestFocusInWindow()
            }
        }

    /** Shows which [question] filters, if any, on the toggle and the Clear button. */
    fun showQuestion(question: String?) {
        toggleButton.text = rankButtonText(question, thresholdSlider.value)
        toggleButton.toolTipText =
            question?.let { "Ranked by “$it”, keeping occurrences ≥ ${thresholdSlider.value}%. Click to edit." }
                ?: "Filter by a yes/no question: the LLM scores each occurrence and every tab keeps the likely yeses"
        clearRankButton.isEnabled = question != null
    }

    /** Distribution of the scores, drawn with the threshold slider. */
    fun showScores(scores: Collection<Double>) = thresholdPanel.setScores(scores)

    private fun buildPanel(): JPanel =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            name = "constructs-rank-panel"
            isOpaque = false
            isVisible = false
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineTop(JBColor.border()),
                    JBUI.Borders.empty(6, 0, 2, 0),
                )
            add(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(
                        JBLabel("Rank by a yes/no question (scored by the LLM; every tab and Export keep only likely yeses)").apply {
                            foreground = UIUtil.getContextHelpForeground()
                            font = JBFont.small()
                        },
                        BorderLayout.WEST,
                    )
                },
                BorderLayout.NORTH,
            )
            add(
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    isOpaque = false
                    add(
                        JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                            isOpaque = false
                            add(questionField, BorderLayout.CENTER)
                            add(
                                JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                                    isOpaque = false
                                    add(rankButton)
                                    add(clearRankButton)
                                },
                                BorderLayout.EAST,
                            )
                        },
                        BorderLayout.NORTH,
                    )
                    add(
                        JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                            isOpaque = false
                            add(JBLabel("Threshold"), BorderLayout.WEST)
                            add(thresholdPanel, BorderLayout.CENTER)
                            add(thresholdLabel, BorderLayout.EAST)
                        },
                        BorderLayout.CENTER,
                    )
                },
                BorderLayout.CENTER,
            )
            add(statusLabel, BorderLayout.SOUTH)
        }

    private companion object {
        /** Starting Noul threshold: above 0.7 reads as yes. */
        const val DEFAULT_THRESHOLD = 70
    }
}
