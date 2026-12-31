package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyLocation
import dev.insight.review.safety.SafetyScore
import dev.insight.review.safety.SafetySeverity
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.checks.SafetyPresetKind
import dev.insight.review.safety.checks.safetyQuestions
import dev.insight.review.safety.keyFindings
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JSlider
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import kotlin.math.roundToInt

/**
 * Yes/no questions asked about every block of every file: the questions, one score histogram per question, one shared
 * threshold, and the blocks of the selected question beside their rows.
 */
internal class SafetyChecksPage(
    private val session: SafetySession,
    parent: Disposable,
    private val estimateDelayMs: Long = 400,
) {
    private val scope = uiCoroutineScope(session.project)
    private var results = CheckResults(emptyList())
    private var resultsKey: Pair<Any?, Int>? = null
    private var syncing = false

    private var estimateInputs: List<Any?>? = null
    private var estimateJob: Job? = null

    private var previewInputs: List<Any?>? = null
    private var previewJob: Job? = null
    private var previewEditor: EditorEx? = null
    private var previewProblem: String? = null

    internal val questions =
        JBTextArea(session.checkQuestions.joinToString("\n"), 5, 40).apply {
            name = "safety-checks-questions"
            accessibleAs("Questions, one per line", "Control Enter runs them")
            emptyText.text = "One yes/no question per line, where yes means a possible problem"
            lineWrap = true
            wrapStyleWord = true
            focusByTab()
        }
    private val countLabel = JLabel().apply { name = "safety-checks-count" }
    internal val runButton =
        JButton("Run", AllIcons.Actions.Execute).apply {
            name = "safety-checks-run"
            addActionListener { run() }
        }
    internal val stopButton =
        JButton("Stop", AllIcons.Actions.Suspend).apply {
            name = "safety-checks-stop"
            addActionListener { session.stop(SafetySource.CHECK) }
        }
    internal val estimateLabel =
        JLabel().apply {
            name = "safety-checks-estimate"
            foreground = UIUtil.getContextHelpForeground()
        }
    internal val unavailable = plainText("safety-checks-unavailable")
    internal val differs =
        plainText("safety-checks-differs").apply {
            text = "The questions above differ from the ones these results belong to. Run to ask them."
        }
    internal val status = plainText("safety-checks-status")

    internal val slider =
        JSlider(0, 100, percentOfThreshold()).apply {
            name = "safety-checks-threshold"
            accessibleAs("Threshold in percent")
        }
    private val thresholdPanel = ThresholdSliderPanel(slider)
    private val thresholdLabel = JLabel().apply { name = "safety-checks-threshold-label" }

    private val questionModel = ReplaceableListModel<String>()
    internal val questionList =
        JBList(questionModel).apply {
            name = "safety-checks-results"
            accessibleAs("Results by question")
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = QuestionRenderer()
            fixedCellHeight = JBUI.scale(28)
            fixedCellWidth = JBUI.scale(100)
        }

    private val blockModel = ReplaceableListModel<SafetyScore>()
    internal val blockList =
        JBList(blockModel).apply {
            name = "safety-checks-blocks"
            accessibleAs("Blocks by score", "Enter opens the source")
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = BlockRenderer()
            // Fixed sizes: the list must not measure thousands of rows.
            fixedCellHeight = JBUI.scale(22)
            fixedCellWidth = JBUI.scale(100)
        }

    private val previewTitle = plainText("safety-checks-preview-title")
    private val previewHost = JPanel(BorderLayout()).apply { name = "safety-checks-preview" }
    internal val previewText: String? get() = previewEditor?.document?.text

    internal val notAskedLabel = plainText("safety-checks-not-asked")
    private val detailsText = plainText("safety-checks-not-asked-details").apply { isFocusable = true }
    private val detailsPane =
        ScrollPaneFactory.createScrollPane(detailsText).apply {
            preferredSize = Dimension(0, JBUI.scale(100))
            isVisible = false
        }
    private val detailsButton =
        JButton("Details").apply {
            name = "safety-checks-details"
            addActionListener {
                detailsPane.isVisible = !detailsPane.isVisible
                detailsPane.parent.revalidate()
            }
        }

    val component: JComponent =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            name = "safety-checks"
            border = JBUI.Borders.empty(8)
            add(inputPanel(), BorderLayout.NORTH)
            add(resultsPanel(), BorderLayout.CENTER)
            add(
                JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(4))).apply {
                    add(notAskedLabel, BorderLayout.CENTER)
                    add(detailsButton, BorderLayout.EAST)
                    add(detailsPane, BorderLayout.SOUTH)
                },
                BorderLayout.SOUTH,
            )
            firstFocus { if (questionModel.size > 0) questionList else questions }
        }

    init {
        Disposer.register(parent) {
            scope.cancel()
            releaseEditor()
        }
        questions.document.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = updateControls()
            },
        )
        questions.getInputMap(JComponent.WHEN_FOCUSED).put(
            KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK),
            "insight.safety.run",
        )
        questions.actionMap.put("insight.safety.run", action { if (runButton.isEnabled) run() })
        slider.addChangeListener {
            if (!syncing) session.checkThreshold = slider.value / 100.0
        }
        questionList.addListSelectionListener { if (!it.valueIsAdjusting && !syncing) showBlocks(reset = true) }
        blockList.addListSelectionListener { if (!it.valueIsAdjusting && !syncing) showPreview() }
        blockList.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "insight.safety.open")
        blockList.actionMap.put("insight.safety.open", action(::openSelected))
        blockList.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2) openSelected()
                }
            },
        )
        blockList.installRowContext(::blockMenu)
        session.addListener(parent, ::refresh)
        refresh()
    }

    private fun inputPanel(): JComponent {
        val label =
            JLabel("Questions, one per line").apply {
                labelFor = questions
                setDisplayedMnemonic('Q')
            }
        val buttons =
            JPanel(WrapLayout(FlowLayout.LEFT)).apply {
                add(safetyPresetButton(SafetyPresetKind.CHECKS, questions, this))
                add(countLabel)
                add(runButton)
                add(stopButton)
                add(estimateLabel)
            }
        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(label, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(questions), BorderLayout.CENTER)
            add(
                JPanel(BorderLayout()).apply {
                    add(buttons, BorderLayout.NORTH)
                    add(unavailable, BorderLayout.CENTER)
                    add(
                        JPanel(BorderLayout()).apply {
                            add(differs, BorderLayout.NORTH)
                            add(status, BorderLayout.SOUTH)
                        },
                        BorderLayout.SOUTH,
                    )
                },
                BorderLayout.SOUTH,
            )
        }
    }

    private fun resultsPanel(): JComponent {
        val threshold =
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                add(JLabel("Threshold").apply { labelFor = slider }, BorderLayout.WEST)
                add(thresholdPanel, BorderLayout.CENTER)
                add(thresholdLabel, BorderLayout.EAST)
            }
        val preview =
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(previewTitle, BorderLayout.NORTH)
                add(previewHost, BorderLayout.CENTER)
                minimumSize = JBUI.size(200, 120)
            }
        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(threshold, BorderLayout.NORTH)
            add(
                JBSplitter(true, 0.35f).apply {
                    firstComponent =
                        ScrollPaneFactory.createScrollPane(questionList).apply {
                            // Three rows and the border, also while a block is previewed below.
                            minimumSize = Dimension(JBUI.scale(200), 3 * questionList.fixedCellHeight + JBUI.scale(4))
                        }
                    secondComponent =
                        adaptiveSplitter(0.45f).apply {
                            firstComponent = ScrollPaneFactory.createScrollPane(blockList).apply { minimumSize = JBUI.size(200, 100) }
                            secondComponent = preview
                        }
                },
                BorderLayout.CENTER,
            )
        }
    }

    private fun percentOfThreshold() = (session.checkThreshold * 100).roundToInt()

    private fun refresh() =
        keepFocusWithin(component, questions) {
            val run = session.runs[SafetySource.CHECK]
            val key = run to (run?.scores?.size ?: 0)
            if (resultsKey?.first !== key.first || resultsKey?.second != key.second) {
                resultsKey = key
                results = CheckResults(run?.scores.orEmpty())
                thresholdPanel.setScores(results.all)
            }
            syncing = true
            if (percentOfThreshold() != slider.value) slider.value = percentOfThreshold()
            thresholdLabel.text = "≥ ${slider.value}%"
            val shown = session.checkQuestions
            questionList.replaceKeepingPlace(questionModel, shown, questionList.selectedValue ?: shown.firstOrNull()) { it }
            if (questionList.selectedIndex < 0 && shown.isNotEmpty()) questionList.selectedIndex = 0
            questionList.emptyText.text = "No checks have run"
            syncing = false
            questionList.repaint()
            showBlocks(reset = false)
            showNotAsked()
            updateControls()
        }

    /** The state of the question field and its buttons, and the notes under them. */
    private fun updateControls() {
        val typed = safetyQuestions(questions.text)
        val progress = session.progress(SafetySource.CHECK)
        val missing = session.checksUnavailable
        countLabel.text = counted(typed.size, "question")
        runButton.isEnabled = typed.isNotEmpty() && missing == null && !progress.running && !session.refreshing
        stopButton.isEnabled = progress.running
        unavailable.text = missing?.let { "Checks cannot run yet: $it" }.orEmpty()
        unavailable.isVisible = missing != null
        differs.isVisible = questionsDiffer(typed, session.checkQuestions)
        status.text =
            listOfNotNull(
                "The review is loading its files.".takeIf { session.refreshing },
                "Running: ${progress.done} of ${progress.total} ${progress.unit}. Results are not complete."
                    .takeIf { progress.running },
                progress.failure?.let { "The last run failed: $it" },
                "The review changed after the run: these results are of the earlier files.".takeIf { progress.stale },
            ).joinToString("\n")
        status.isVisible = status.text.isNotEmpty()
        scheduleEstimate(typed, missing == null && !progress.running && !session.refreshing)
    }

    private fun scheduleEstimate(
        typed: List<String>,
        possible: Boolean,
    ) {
        // What a run costs changes with the questions, the files, and the answers already known.
        val run = session.runs[SafetySource.CHECK]
        val stale = session.progress(SafetySource.CHECK).stale
        val inputs = listOf(typed, possible, session.fileCount, stale, run?.scores?.size)
        if (inputs == estimateInputs) return
        estimateInputs = inputs
        estimateJob?.cancel()
        estimateLabel.text = ""
        if (typed.isEmpty() || !possible) return
        estimateJob =
            scope.launch {
                delay(estimateDelayMs)
                val next =
                    try {
                        session.estimateChecks(typed)
                    } catch (e: Exception) {
                        if (e is CancellationException || e is ControlFlowException) throw e
                        estimateLabel.text = "Could not estimate the number of requests"
                        return@launch
                    }
                estimateLabel.text = "About ${counted(next.requests, "request")}"
            }
    }

    /** The session asks before a large run. */
    private fun run() {
        val typed = safetyQuestions(questions.text)
        if (typed.isNotEmpty()) session.runChecks(typed)
    }

    private fun showBlocks(reset: Boolean) {
        val question = questionList.selectedValue
        val selected = blockList.selectedValue?.takeUnless { reset }?.let { it.path to it.rows }
        syncing = true
        if (reset) {
            blockList.clearSelection()
            blockModel.replace(emptyList())
        }
        blockList.replaceKeepingPlace(blockModel, question?.let(results::blocks).orEmpty(), selected) { it.path to it.rows }
        syncing = false
        blockList.emptyText.text =
            when {
                session.runs[SafetySource.CHECK] == null -> "No checks have run"
                session.progress(SafetySource.CHECK).running -> "Waiting for answers"
                else -> "No block was answered. This does not mean there is no problem."
            }
        blockList.repaint()
        showPreview()
    }

    private fun showPreview() {
        val block = blockList.selectedValue
        val progress = session.progress(SafetySource.CHECK)
        val inputs = block?.let { listOf(it.path, it.rows, progress.stale, progress.running, session.refreshing) }
        if (inputs != previewInputs) previewProblem = null
        previewTitle.text =
            previewProblem ?: if (block == null) {
                "Select a block to read its rows."
            } else {
                val unit = if (session.isDiff) "diff rows" else "lines"
                "${block.path}, $unit ${rowsText(block.rows)}: ${scorePercent(block.score)}% yes"
            }
        if (inputs == previewInputs) return
        val moved = inputs?.take(2) != previewInputs?.take(2)
        previewInputs = inputs
        previewJob?.cancel()
        // Rows of another block must not stay under this title while the new ones load.
        if (moved) replacePreview(null)
        if (block == null) return
        previewJob =
            scope.launch {
                val evidence = session.evidence(block.path)
                when {
                    evidence == null -> showPreviewProblem("The file is no longer in the review or cannot be read.")
                    block.rows.last > evidence.rows.size -> showPreviewProblem("The file changed: these rows are no longer there.")
                    else -> showRows(evidence, block.rows)
                }
            }
    }

    private fun showRows(
        evidence: SafetyEvidence,
        rows: IntRange,
    ) {
        val text = evidence.excerpt(rows)
        if (previewEditor?.document?.text == text) return
        val factory = EditorFactory.getInstance()
        val editor = factory.createViewer(factory.createDocument(text), session.project) as EditorEx
        val path = if (evidence.isPatch) "${evidence.file.path}.diff" else evidence.file.path
        editor.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(session.project, path)
        editor.settings.apply {
            isLineNumbersShown = true
            isFoldingOutlineShown = false
            isLineMarkerAreaShown = false
            additionalLinesCount = 0
        }
        editor.gutter.setLineNumberConverter(
            object : LineNumberConverter {
                override fun convert(
                    editor: Editor,
                    lineNumber: Int,
                ) = rows.first + lineNumber - 1

                override fun getMaxLineNumber(editor: Editor) = rows.last
            },
        )
        editor.contentComponent.accessibleAs("Rows of the selected block")
        ReviewCodeNavigation.install(editor, session.project) { line, column -> safetyCodeLocation(evidence, rows.first + line, column) }
        replacePreview(editor)
    }

    private fun showPreviewProblem(message: String) {
        previewProblem = message
        replacePreview(null)
        previewTitle.text = message
    }

    private fun replacePreview(editor: EditorEx?) =
        keepFocusWithin(previewHost, blockList) {
            previewHost.removeAll()
            releaseEditor()
            previewEditor = editor
            if (editor != null) previewHost.add(editor.component, BorderLayout.CENTER)
            previewHost.revalidate()
            previewHost.repaint()
        }

    private fun releaseEditor() {
        previewEditor?.let { if (!it.isDisposed) EditorFactory.getInstance().releaseEditor(it) }
        previewEditor = null
    }

    internal fun blockMenu(at: RelativePoint? = null): JPopupMenu =
        JPopupMenu().apply {
            val block = blockList.selectedValue ?: return@apply
            add(plainMenuItem("Open", ::openSelected))
            val file = session.files(setOf(block.path))[block.path] ?: return@apply
            addSafetyContext(session.project, blockList, at, listOf(safetyEvidencePlace(file, "Check: ${block.question}", block.rows)))
        }

    private fun openSelected() {
        val block = blockList.selectedValue ?: return
        scope.launch {
            val evidence = session.evidence(block.path) ?: return@launch showPreviewProblem("The file cannot be opened.")
            // Also for blocks below the threshold, which are not among the session's findings.
            val finding =
                SafetyFinding(
                    source = SafetySource.CHECK,
                    origin = "Checks",
                    rule = block.question,
                    title = block.question,
                    detail = "Answered yes with ${scorePercent(block.score)}% probability.",
                    severity = SafetySeverity.UNRATED,
                    location = evidence.location(block.rows) ?: SafetyLocation(block.path, null),
                    excerpt = evidence.excerpt(block.rows),
                    score = block.score,
                    onChangedLine = evidence.touchesChange(block.rows),
                )
            session.open(keyFindings(listOf(finding)).single())
        }
    }

    private fun showNotAsked() {
        val run = session.runs[SafetySource.CHECK]
        val running = session.progress(SafetySource.CHECK).running
        val missed = run?.let(::notAsked)
        notAskedLabel.text =
            when {
                run == null -> ""
                missed != null -> missed.summary
                running -> ""
                else -> "Every listed row was sent. A low score does not prove that the code is safe."
            }
        notAskedLabel.isVisible = notAskedLabel.text.isNotEmpty()
        val details = missed?.details.orEmpty()
        val more = if (details.size > MAX_DETAILS) "\nand ${details.size - MAX_DETAILS} more" else ""
        val text = details.take(MAX_DETAILS).joinToString("\n") + more
        if (detailsText.text != text) {
            detailsText.text = text
            detailsText.caretPosition = 0
        }
        detailsButton.isVisible = details.isNotEmpty()
        if (details.isEmpty()) detailsPane.isVisible = false
    }

    /** The question, the spread of its scores, and how many blocks reach the threshold. */
    private inner class QuestionRenderer : ListCellRenderer<String> {
        private var counts = IntArray(SCORE_HISTOGRAM_BINS)
        private val text =
            object : ColoredListCellRenderer<String>() {
                override fun customizeCellRenderer(
                    list: JList<out String>,
                    value: String,
                    index: Int,
                    selected: Boolean,
                    hasFocus: Boolean,
                ) {
                    append(value)
                }
            }
        private val count = JLabel()
        private val bars =
            object : AccessibleCanvas() {
                override fun paintComponent(g: Graphics) {
                    val max = counts.max()
                    val base = height - JBUI.scale(3)
                    for (bin in counts.indices) {
                        val bar = histogramBarHeight(counts[bin], max, base - JBUI.scale(3))
                        val x = width * bin / counts.size
                        g.color = if (binReachesThreshold(bin, counts.size, slider.value)) ACCENT else MUTED
                        g.fillRect(x, base - bar, maxOf(1, width / counts.size - 1), bar)
                    }
                    // The threshold as a line, so that the two sides do not differ by colour alone.
                    g.color = UIUtil.getLabelForeground()
                    g.fillRect(minOf(width - 1, width * slider.value / 100), 0, JBUI.scale(1), height)
                }
            }.apply { preferredSize = Dimension(JBUI.scale(100), JBUI.scale(24)) }
        private val panel =
            object : JPanel(BorderLayout(JBUI.scale(8), 0)) {
                override fun getAccessibleContext() = text.accessibleContext
            }.apply {
                border = JBUI.Borders.emptyRight(8)
                add(text, BorderLayout.CENTER)
                add(
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        add(bars, BorderLayout.CENTER)
                        add(count, BorderLayout.EAST)
                    },
                    BorderLayout.EAST,
                )
            }

        override fun getListCellRendererComponent(
            list: JList<out String>,
            value: String,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ): JComponent {
            text.getListCellRendererComponent(list, value, index, selected, hasFocus)
            text.isOpaque = false
            counts = scoreHistogram(results.scores(value).map { it.score })
            val summary = "${results.atLeast(value, session.checkThreshold)} of ${results.scores(value).size} blocks"
            count.text = summary
            count.foreground = UIUtil.getListForeground(selected, list.hasFocus())
            panel.background = UIUtil.getListBackground(selected, list.hasFocus())
            panel.toolTipText = plainTooltip("$value\n$summary at or above ${slider.value}%")
            text.accessibleContext.accessibleName = "$value, $summary at or above ${slider.value} percent"
            return panel
        }
    }

    /** Score first, so that a long path cut off at the edge does not hide it. */
    private inner class BlockRenderer : ColoredListCellRenderer<SafetyScore>() {
        override fun customizeCellRenderer(
            list: JList<out SafetyScore>,
            value: SafetyScore,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ) {
            val below = value.score < session.checkThreshold
            val main = if (below) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES
            append("${scorePercent(value.score)}%  ", if (below) main else SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            append("${value.path}:${rowsText(value.rows)}", main)
            if (below) append("  below threshold", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            toolTipText = plainTooltip("${value.path}:${rowsText(value.rows)}")
        }
    }

    private fun action(run: () -> Unit) =
        object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = run()
        }

    private companion object {
        const val MAX_DETAILS = 500
        val ACCENT = JBColor(0x3574F0, 0x548AF7)
        val MUTED = JBColor(0xC9CCD6, 0x4E5157)
    }
}
