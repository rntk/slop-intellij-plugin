package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.chat.ChatBusyRow
import dev.insight.chat.DeferredBody
import dev.insight.chat.WidthPropagatingStackLayout
import dev.insight.chat.createCopyMessageButton
import dev.insight.chat.scrollBarCanScroll
import dev.insight.core.WHITESPACE_RUN
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.linkedtext.ReportLink
import dev.insight.model.PatchSource
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.constructs.BatchChatAnswer
import dev.insight.review.constructs.BatchChatCase
import dev.insight.review.constructs.ConstructSide
import dev.insight.review.constructs.batchChatPreviewLine
import dev.insight.review.constructs.constructSourceText
import dev.insight.review.constructs.extractSnippet
import dev.insight.review.constructs.formatConstructLineSpan
import dev.insight.ui.installContextKeys
import dev.insight.ui.keyboardReachable
import dev.insight.ui.paintFocusRing
import dev.insight.ui.showFocusRing
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities

internal enum class ConstructAnswerCardTab {
    RESPONSE,
    SOURCE,
}

/** All that a [ConstructAnswerCard] shows about its occurrence, apart from the occurrence itself. */
internal data class ConstructAnswerCardState(
    val question: String?,
    val answer: BatchChatAnswer?,
    val failure: String?,
    val running: Boolean,
    val pending: Boolean,
    val toolNote: String?,
    val collapsed: Boolean,
    val tab: ConstructAnswerCardTab,
    val fullFileSource: Boolean,
    val batchRunning: Boolean,
    val followUps: Int,
)

/**
 * What a [ConstructAnswerCard] needs from the list showing it. The list keeps the view state per case, since a card may be
 * replaced while its case stays. The setters only store; the card renders itself afterwards.
 */
internal interface ConstructAnswerCardHost {
    fun state(caseId: String): ConstructAnswerCardState

    /** True while the follow-up chat about [caseId] is docked. */
    fun isChatShown(caseId: String): Boolean

    /** The file of [case] as the review has it now, or as it was when the case was made. */
    fun source(case: BatchChatCase): ReviewSource?

    /** Opens the links of the answer about [case]; null without a project. */
    fun linkNavigator(case: BatchChatCase): ContextualLinkedTextNavigator?

    fun contextMenu(
        case: BatchChatCase,
        at: RelativePoint,
    ): JPopupMenu

    fun setCollapsed(
        caseId: String,
        collapsed: Boolean,
    )

    fun setTab(
        caseId: String,
        tab: ConstructAnswerCardTab,
    )

    fun setFullFileSource(
        caseId: String,
        fullFile: Boolean,
    )

    /** Asks the current question about [caseId] only. */
    fun ask(caseId: String)

    fun retry(caseId: String)

    fun openThread(caseId: String)

    fun revealInBrowse(case: BatchChatCase)

    fun openInEditor(case: BatchChatCase)

    /** The card may have another height, so the list must lay out again. */
    fun cardResized()

    /** Scrolls the list by a wheel [event] that the card's source viewer cannot use. */
    fun scrollList(event: MouseWheelEvent)
}

/**
 * Structured card for a single construct occurrence with a tabbed header to switch inline
 * between the LLM response and the occurrence's source code.
 * Uses [WidthPropagatingStackLayout] so wrapped Markdown/links measure accurately at the card width.
 */
internal class ConstructAnswerCard(
    private val project: Project?,
    /** Where answers resolve their links. */
    private val scope: () -> CoroutineScope,
    private val host: ConstructAnswerCardHost,
    val case: BatchChatCase,
    val showFileName: Boolean,
    private val showDiffTag: Boolean,
) : JPanel(WidthPropagatingStackLayout(0)) {
    var answer: BatchChatAnswer? = null
        private set

    private var hovered = false
    private val toggleButton =
        compactIconButton(AllIcons.General.ArrowDown, "Collapse or expand answer") {
            host.setCollapsed(case.id, !state().collapsed)
            syncExpandedState()
            host.cardResized()
        }.apply { name = "construct-answers-card-toggle" }

    private val responseTabButton =
        HeaderTabButton(
            "Response",
            AllIcons.Toolwindows.ToolWindowMessages,
        ) {
            selectTab(ConstructAnswerCardTab.RESPONSE)
        }.apply {
            name = "construct-answers-card-tab-response"
            toolTipText = "Show the LLM response"
        }

    private val sourceTabButton =
        HeaderTabButton(
            "Source",
            FileTypeManager.getInstance().getFileTypeByFileName(case.file.path.substringAfterLast('/')).icon,
        ) {
            selectTab(ConstructAnswerCardTab.SOURCE)
        }.apply {
            name = "construct-answers-card-tab-source"
            toolTipText = "Show the source code for this occurrence"
        }

    private val chatButton =
        compactIconButton(
            AllIcons.Toolwindows.ToolWindowMessages,
            "Continue interactive follow-up chat for this occurrence",
        ) {
            host.openThread(case.id)
        }.apply {
            name = "construct-answers-card-chat"
            isVisible = project != null
        }

    private val viewButton =
        compactIconButton(AllIcons.Actions.Preview, "Show in Browse tab") {
            host.revealInBrowse(case)
        }.apply { name = "construct-answers-card-view" }

    private val openButton =
        compactIconButton(AllIcons.Actions.EditSource, "Open in Editor") {
            host.openInEditor(case)
        }.apply { name = "construct-answers-card-open" }

    private val copyHost = JPanel(BorderLayout()).apply { isOpaque = false }
    private val statusBadge =
        JBLabel().apply {
            font = JBUI.Fonts.smallFont().deriveFont(Font.BOLD)
            border = JBUI.Borders.empty(1, 6)
        }

    private val bodyPanel =
        JPanel(WidthPropagatingStackLayout(JBUI.scale(6))).apply {
            isOpaque = false
            border = JBUI.Borders.empty(8, 12, 10, 12)
        }

    /** The shown answer; null while the card shows something else. */
    var answerBody: DeferredBody? = null
        private set
    private var busyRow: ChatBusyRow? = null
    private var sourceEditor: EditorEx? = null
    private var sourceEditorFullFile: Boolean = false
    private var sourceContainer: JComponent? = null

    /** What the card was last rendered from; [refreshIfStale] skips rendering while it still matches. */
    private var renderedState: ConstructAnswerCardState? = null

    init {
        name = "construct-answers-card:${case.id}"
        isOpaque = false
        add(buildHeader())
        add(bodyPanel)
        installCardContext()
        refreshState()
    }

    fun activeTab(): ConstructAnswerCardTab = state().tab

    fun selectTab(tab: ConstructAnswerCardTab) {
        val wasCollapsed = state().collapsed
        host.setCollapsed(case.id, false)
        if (!wasCollapsed && activeTab() == tab) return
        host.setTab(case.id, tab)
        renderBody()
        revalidate()
        repaint()
        host.cardResized()
    }

    fun hasLiveSourceEditor(): Boolean = sourceEditor?.isDisposed == false

    fun sourceViewerText(): String? = sourceEditor?.takeIf { !it.isDisposed }?.document?.text

    fun dispose() {
        releaseSourceEditor()
    }

    private fun releaseSourceEditor() {
        sourceContainer = null
        sourceEditor?.let { editor ->
            sourceEditor = null
            if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
        }
    }

    private fun buildHeader(): JComponent {
        val header =
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                border =
                    JBUI.Borders.compound(
                        JBUI.Borders.customLineBottom(CARD_DIVIDER),
                        JBUI.Borders.empty(0, 10, 0, 10),
                    )
            }
        val tags =
            JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                border = JBUI.Borders.empty(6, 0)
                add(toggleButton)
                add(JBLabel(iconForKind(case.range.kind)))
                val titleText =
                    if (showFileName) {
                        "${case.file.path.substringAfterLast('/')}:${formatConstructLineSpan(case.range)}"
                    } else {
                        formatConstructLineSpan(case.range)
                    }
                add(
                    JBLabel(titleText).apply {
                        font = JBFont.label().asBold()
                        toolTipText = "${case.file.path}:${formatConstructLineSpan(case.range)}"
                        installContextPopup(this, ::cardMenu)
                    },
                )
                add(PillLabel("${case.range.kind.label} · ${case.range.label}", KIND_PILL_BG, KIND_PILL_FG))
                if (showDiffTag) {
                    add(PillLabel("diff", DIFF_PILL_BG, DIFF_PILL_FG))
                }
            }
        val tabDivider =
            JPanel().apply {
                isOpaque = true
                background = CARD_DIVIDER
                preferredSize = Dimension(JBUI.scale(1), JBUI.scale(16))
                minimumSize = preferredSize
                maximumSize = preferredSize
            }
        val tabBar =
            JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                isOpaque = false
                add(responseTabButton)
                add(sourceTabButton)
            }
        val west =
            JPanel(GridBagLayout()).apply {
                isOpaque = false
                add(
                    tags,
                    GridBagConstraints().apply {
                        gridx = 0
                        gridy = 0
                        anchor = GridBagConstraints.CENTER
                    },
                )
                add(
                    tabDivider,
                    GridBagConstraints().apply {
                        gridx = 1
                        gridy = 0
                        insets = JBUI.insets(0, 4, 0, 2)
                        anchor = GridBagConstraints.CENTER
                    },
                )
                add(
                    tabBar,
                    GridBagConstraints().apply {
                        gridx = 2
                        gridy = 0
                        fill = GridBagConstraints.VERTICAL
                        weighty = 1.0
                    },
                )
            }
        val left =
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(west, BorderLayout.WEST)
                if (case.range.summary.isNotBlank()) {
                    val trimmed =
                        case.range.summary
                            .replace(WHITESPACE_RUN, " ")
                            .trim()
                    add(
                        JBLabel(trimmed).apply {
                            foreground = UIUtil.getContextHelpForeground()
                            font = JBFont.small()
                            border = JBUI.Borders.empty(6, 0)
                            toolTipText = case.range.summary
                            minimumSize = Dimension(0, preferredSize.height)
                        },
                        BorderLayout.CENTER,
                    )
                }
            }
        val right =
            JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                border = JBUI.Borders.empty(6, 0)
                add(statusBadge)
                add(copyHost)
                add(chatButton)
                add(viewButton)
                add(openButton)
            }
        val east =
            JPanel(GridBagLayout()).apply {
                isOpaque = false
                add(
                    right,
                    GridBagConstraints().apply {
                        anchor = GridBagConstraints.CENTER
                    },
                )
            }
        header.add(left, BorderLayout.CENTER)
        header.add(east, BorderLayout.EAST)
        installThreadClickTarget(header)
        installThreadClickTarget(tags)
        installThreadClickTarget(west)
        installThreadClickTarget(left)
        return header
    }

    /** The card's menu: Context… for its occurrence, then the actions of its header buttons. */
    private fun cardMenu(at: RelativePoint): JPopupMenu {
        val menu = host.contextMenu(case, at)
        if (project != null) {
            menu.add(
                JMenuItem(
                    "Follow-up chat",
                    AllIcons.Toolwindows.ToolWindowMessages,
                ).apply { addActionListener { host.openThread(case.id) } },
            )
        }
        menu.add(
            JMenuItem(
                "Show in Browse tab",
                AllIcons.Actions.Preview,
            ).apply { addActionListener { host.revealInBrowse(case) } },
        )
        return menu
    }

    private fun installCardContext() {
        installContextKeys(
            this,
            focusedBounds = { Rectangle(0, 0, width, minOf(height, JBUI.scale(40))) },
            showMenu = { at -> cardMenu(at).show(at.component, at.originalPoint.x, at.originalPoint.y) },
            showPicker = { at -> cardMenu(at).runContextItem(at.component as JComponent, at.originalPoint.x, at.originalPoint.y) },
        )
    }

    private fun installThreadClickTarget(component: JComponent) {
        if (project == null) return
        installContextPopup(component, ::cardMenu)
        component.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        component.addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) host.openThread(case.id)
                }
            },
        )
    }

    private fun state(): ConstructAnswerCardState = host.state(case.id)

    /** Renders the card again only if its answer, run state or view changed since it was last rendered. */
    fun refreshIfStale() {
        if (renderedState != state()) refreshState()
    }

    /** Releases the source viewer while the card is hidden; showing the card again renders it anew. */
    fun park() {
        if (!hasLiveSourceEditor()) return
        releaseSourceEditor()
        renderedState = null
    }

    fun refreshState() {
        val state = state()
        renderedState = state
        answer = state.answer

        copyHost.removeAll()
        answer?.let { ans ->
            if (ans.markdown.isNotBlank()) {
                copyHost.add(createCopyMessageButton(ans.markdown, "construct-answers-card"), BorderLayout.CENTER)
            }
        }

        refreshBadge()
        renderBody()
        revalidate()
        repaint()
    }

    fun refreshBadge() {
        val state = state()
        val followUps = state.followUps
        renderedState = renderedState?.copy(followUps = followUps)
        when {
            followUps > 0 -> {
                statusBadge.isVisible = true
                statusBadge.text = if (followUps == 1) "1 follow-up" else "$followUps follow-ups"
                statusBadge.foreground = ACTIVE_ACCENT
            }
            state.running -> {
                statusBadge.isVisible = true
                statusBadge.text = "Asking…"
                statusBadge.foreground = UIUtil.getContextHelpForeground()
            }
            state.pending -> {
                statusBadge.isVisible = true
                statusBadge.text = "Queued"
                statusBadge.foreground = UIUtil.getContextHelpForeground()
            }
            state.failure != null -> {
                statusBadge.isVisible = true
                statusBadge.text = "Failed"
                statusBadge.foreground = NamedColorUtil.getErrorForeground()
            }
            else -> {
                statusBadge.isVisible = false
                statusBadge.text = ""
            }
        }
    }

    fun syncExpandedState() {
        renderBody()
        revalidate()
        repaint()
    }

    fun renderedLinks(): List<ReportLink> = (answerBody?.content as? LinkedTextPane)?.renderedLinks.orEmpty()

    fun updateBusyLabel(text: String) {
        busyRow?.let {
            it.setLabel(text)
            renderedState = renderedState?.copy(toolNote = text)
        }
    }

    /** Renders the body from the current state, but with the [answer] of the last [refreshState]. */
    private fun renderBody() {
        val state = state().copy(answer = answer)
        val currentAnswer = state.answer
        val error = state.failure
        bodyPanel.removeAll()
        busyRow = null
        val previousBody = answerBody
        answerBody = null
        responseTabButton.active = state.tab == ConstructAnswerCardTab.RESPONSE
        sourceTabButton.active = state.tab == ConstructAnswerCardTab.SOURCE
        val collapsed = state.collapsed
        renderedState = renderedState?.let { state.copy(question = it.question, followUps = it.followUps) }
        toggleButton.icon = if (collapsed) AllIcons.General.ArrowRight else AllIcons.General.ArrowDown

        if (collapsed) {
            releaseSourceEditor()
            val preview =
                when {
                    currentAnswer != null -> batchChatPreviewLine(currentAnswer.markdown).ifEmpty { "(Empty reply)" }
                    state.running -> state.toolNote ?: "Asking LLM about this occurrence…"
                    state.pending -> "Waiting in queue…"
                    error != null -> "Request failed: $error"
                    else -> "Not answered yet."
                }
            val label =
                JBLabel(preview).apply {
                    foreground = if (error != null) NamedColorUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
                    font = JBUI.Fonts.smallFont()
                    toolTipText = "Click to open follow-up chat or expand card"
                }
            installThreadClickTarget(label)
            bodyPanel.add(label)
            return
        }

        if (state.tab == ConstructAnswerCardTab.SOURCE) {
            renderSourceBody(state.fullFileSource)
            return
        }

        releaseSourceEditor()
        when {
            currentAnswer != null -> {
                // The same answer keeps its body, so a state change neither renders it again nor loses its height.
                val body =
                    previousBody?.takeIf { it.text == currentAnswer.markdown }
                        ?: DeferredBody(currentAnswer.markdown) { answerComponent(currentAnswer.markdown) }
                answerBody = body
                bodyPanel.add(body)
                val footer =
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        border = JBUI.Borders.emptyTop(2)
                        val modelText = currentAnswer.model?.let { "Answered by $it" } ?: "Answered"
                        add(
                            JBLabel(modelText).apply {
                                foreground = UIUtil.getContextHelpForeground()
                                font = JBUI.Fonts.smallFont()
                            },
                            BorderLayout.WEST,
                        )
                        if (project != null) {
                            add(
                                JBLabel("Click to continue chat →").apply {
                                    foreground = ACTIVE_ACCENT
                                    font = JBUI.Fonts.smallFont()
                                },
                                BorderLayout.EAST,
                            )
                            installThreadClickTarget(this)
                        }
                    }
                bodyPanel.add(footer)
            }
            state.running -> {
                val label = state.toolNote ?: "Asking LLM about this occurrence…"
                bodyPanel.add(ChatBusyRow(label).also { busyRow = it })
            }
            state.pending -> {
                bodyPanel.add(
                    JBLabel("Waiting in queue…").apply {
                        foreground = UIUtil.getContextHelpForeground()
                        font = JBUI.Fonts.smallFont()
                    },
                )
            }
            error != null -> {
                val constructRow =
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        add(
                            JBLabel("Request failed: $error").apply {
                                foreground = NamedColorUtil.getErrorForeground()
                            },
                            BorderLayout.CENTER,
                        )
                        add(
                            JButton("Retry", AllIcons.Actions.Refresh).apply {
                                name = "construct-answers-card-retry"
                                isEnabled = !state.batchRunning
                                keyboardReachable()
                                addActionListener { host.retry(case.id) }
                            },
                            BorderLayout.EAST,
                        )
                    }
                bodyPanel.add(constructRow)
            }
            else -> {
                val askRow =
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        add(
                            JBLabel("Not answered yet. Answer this occurrence only, or click Get answers for all.").apply {
                                foreground = UIUtil.getContextHelpForeground()
                                font = JBUI.Fonts.smallFont()
                            },
                            BorderLayout.CENTER,
                        )
                        add(
                            JButton("Answer this one").apply {
                                name = "construct-answers-card-ask"
                                toolTipText = "Ask the current question about this occurrence only"
                                isEnabled = !state.batchRunning
                                keyboardReachable()
                                addActionListener { host.ask(case.id) }
                            },
                            BorderLayout.EAST,
                        )
                    }
                bodyPanel.add(askRow)
            }
        }
    }

    private fun answerComponent(text: String): JComponent =
        if (project != null) {
            LinkedTextPane(project, scope()).apply {
                border = JBUI.Borders.empty()
                navigator = host.linkNavigator(case)
                onRendered = {
                    revalidate()
                    repaint()
                    host.cardResized()
                }
                markdown = text
            }
        } else {
            JBTextArea(text).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                isOpaque = false
                font = UIUtil.getLabelFont()
                border = JBUI.Borders.empty()
            }
        }

    private fun renderSourceBody(fullFile: Boolean) {
        val liveSource = host.source(case)
        val rawText = constructSourceText(liveSource, case.range.side)
        if (rawText == null) {
            releaseSourceEditor()
            bodyPanel.add(
                JBLabel("Source text unavailable for ${case.file.path}").apply {
                    foreground = UIUtil.getContextHelpForeground()
                    font = JBUI.Fonts.smallFont()
                },
            )
            return
        }

        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val cachedContainer = sourceContainer
        if (sourceEditor != null && !sourceEditor!!.isDisposed && sourceEditorFullFile == fullFile && cachedContainer != null) {
            bodyPanel.add(cachedContainer)
            return
        }

        releaseSourceEditor()
        val snippetData =
            if (fullFile) {
                null
            } else {
                extractSnippet(normalized, case.range.startLine, case.range.endLine, SOURCE_SNIPPET_CONTEXT_LINES)
            }
        val totalLines = countNormalizedLines(normalized)
        val shownText = snippetData?.text ?: normalized
        val document = EditorFactory.getInstance().createDocument(shownText)
        val created = EditorFactory.getInstance().createViewer(document, project) as EditorEx
        created.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, case.file.path)
        created.settings.apply {
            isLineNumbersShown = true
            isFoldingOutlineShown = false
            isLineMarkerAreaShown = false
            isUseSoftWraps = false
            additionalLinesCount = 0
            additionalColumnsCount = 0
            isCaretRowShown = false
        }
        if (snippetData != null) {
            created.gutter.setLineNumberConverter(
                object : LineNumberConverter {
                    override fun convert(
                        editor: Editor,
                        lineNumber: Int,
                    ): Int = snippetData.firstLine + lineNumber - 1

                    override fun getMaxLineNumber(editor: Editor): Int = snippetData.lastLine
                },
            )
        }

        if (document.lineCount > 0) {
            val firstVisibleLine = snippetData?.firstLine ?: 1
            val startZero = (case.range.startLine - firstVisibleLine).coerceIn(0, document.lineCount - 1)
            val endZero = (case.range.endLine - firstVisibleLine).coerceIn(startZero, document.lineCount - 1)
            val attrs =
                EditorColorsManager
                    .getInstance()
                    .globalScheme
                    .getAttributes(EditorColors.TEXT_SEARCH_RESULT_ATTRIBUTES)
                    ?: TextAttributes().apply { backgroundColor = SOURCE_HIGHLIGHT_BG }
            created.markupModel.addRangeHighlighter(
                document.getLineStartOffset(startZero),
                document.getLineEndOffset(endZero),
                HighlighterLayer.SELECTION - 1,
                attrs,
                HighlighterTargetArea.LINES_IN_RANGE,
            )
            created.caretModel.moveToOffset(document.getLineStartOffset(startZero))
            created.scrollingModel.scrollToCaret(ScrollType.CENTER)
        }

        if (project != null) {
            ReviewCodeNavigation.install(created, project) { line, column ->
                if (line !in 0 until created.document.lineCount) {
                    null
                } else {
                    val fileLine = (snippetData?.firstLine ?: 1) + line
                    val sourceSide =
                        if (liveSource is PatchSource) {
                            if (case.range.side == ConstructSide.BEFORE) SourceSide.BEFORE else SourceSide.AFTER
                        } else {
                            SourceSide.CURRENT
                        }
                    ReviewCodeLocation(
                        path = case.file.path,
                        text = normalized,
                        line = fileLine,
                        column = column,
                        absolutePath = case.file.absolutePath.takeIf { it.isNotEmpty() },
                        side = sourceSide,
                        reviewFile = liveSource as? ReviewFile,
                    )
                }
            }
        }

        val forwardWheel =
            MouseWheelListener { event ->
                val canScrollVertically = scrollBarCanScroll(created.scrollPane.verticalScrollBar)
                if (!event.isShiftDown && !canScrollVertically) {
                    host.scrollList(event)
                    event.consume()
                }
            }
        listOf(created.contentComponent, created.gutterComponentEx, created.scrollPane).forEach {
            it.addMouseWheelListener(forwardWheel)
        }

        val lineHeight = created.lineHeight.coerceAtLeast(JBUI.scale(16))
        val rawHeight = document.lineCount.coerceAtLeast(1) * lineHeight + JBUI.scale(10)
        val minH = if (fullFile) JBUI.scale(120) else JBUI.scale(60)
        val maxH = if (fullFile) JBUI.scale(420) else JBUI.scale(340)
        val viewerHeight = rawHeight.coerceIn(minH, maxH)

        val editorFrame =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.customLine(CARD_BORDER, 1)
                preferredSize = Dimension(0, viewerHeight)
                add(created.component, BorderLayout.CENTER)
            }

        val footer =
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                val shownCount = snippetData?.let { it.lastLine - it.firstLine + 1 } ?: totalLines
                val infoText =
                    if (snippetData != null) {
                        "Lines ${snippetData.firstLine}–${snippetData.lastLine} of $totalLines"
                    } else {
                        "Full file · $totalLines ${if (totalLines == 1) "line" else "lines"}"
                    }
                add(
                    JBLabel(infoText).apply {
                        foreground = UIUtil.getContextHelpForeground()
                        font = JBUI.Fonts.smallFont()
                        toolTipText = case.file.path
                    },
                    BorderLayout.WEST,
                )

                val snippetWouldTrim = totalLines > shownCount || fullFile
                if (snippetWouldTrim) {
                    val modeButton =
                        JButton(if (fullFile) "Show snippet" else "Show full file").apply {
                            name = "construct-answers-card-source-mode"
                            isContentAreaFilled = false
                            isBorderPainted = false
                            isFocusPainted = false
                            font = JBUI.Fonts.smallFont()
                            foreground = ACTIVE_ACCENT
                            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                            border = JBUI.Borders.empty(1, 4)
                            keyboardReachable()
                            showFocusRing()
                            addActionListener {
                                host.setFullFileSource(case.id, !state().fullFileSource)
                                renderBody()
                                this@ConstructAnswerCard.revalidate()
                                this@ConstructAnswerCard.repaint()
                                host.cardResized()
                            }
                        }
                    add(modeButton, BorderLayout.EAST)
                }
            }

        val container =
            JPanel(WidthPropagatingStackLayout(JBUI.scale(6))).apply {
                isOpaque = false
                add(editorFrame)
                add(footer)
            }

        sourceEditor = created
        sourceEditorFullFile = fullFile
        sourceContainer = container
        bodyPanel.add(container)
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8)
            val isSelected = host.isChatShown(case.id)
            g2.color =
                when {
                    isSelected -> CARD_SELECTED_BG
                    hovered -> CARD_HOVER_BG
                    else -> CARD_BG
                }
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = if (isSelected) ACTIVE_ACCENT else CARD_BORDER
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            if (isSelected) {
                val stripeWidth = JBUI.scale(3)
                g2.color = ACTIVE_ACCENT
                g2.fillRoundRect(0, 0, stripeWidth, height - 1, arc, arc)
            }
        } finally {
            g2.dispose()
        }
    }
}

private class HeaderTabButton(
    label: String,
    icon: Icon?,
    onSelect: () -> Unit,
) : JButton(label, icon) {
    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            syncStyle()
            repaint()
        }

    private var hovered: Boolean = false

    init {
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = JBUI.Borders.empty(7, 10, 8, 10)
        iconTextGap = JBUI.scale(5)
        keyboardReachable()
        syncStyle()
        addActionListener { onSelect() }
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }
            },
        )
    }

    private fun syncStyle() {
        font = if (active) JBFont.label().asBold() else JBFont.label()
        foreground = if (active) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
    }

    override fun paintComponent(g: Graphics) {
        if (hovered && !active) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = TAB_HOVER_BG
                val insetX = JBUI.scale(3)
                val insetY = JBUI.scale(4)
                val arc = JBUI.scale(6)
                g2.fillRoundRect(insetX, insetY, width - insetX * 2, height - insetY * 2, arc, arc)
            } finally {
                g2.dispose()
            }
        }
        super.paintComponent(g)
        if (active) {
            val g2 = g.create() as Graphics2D
            try {
                val barHeight = JBUI.scale(2)
                g2.color = ACTIVE_ACCENT
                g2.fillRect(JBUI.scale(6), height - barHeight, (width - JBUI.scale(12)).coerceAtLeast(0), barHeight)
            } finally {
                g2.dispose()
            }
        }
        if (hasFocus()) paintFocusRing(g, this, 6)
    }
}

private class PillLabel(
    text: String,
    private val bg: Color,
    fg: Color,
) : JBLabel(text) {
    init {
        isOpaque = false
        foreground = fg
        font = JBUI.Fonts.smallFont()
        border = JBUI.Borders.empty(1, 6)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(10)
            g2.color = bg
            g2.fillRoundRect(0, 0, width, height, arc, arc)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

internal fun compactIconButton(
    icon: Icon,
    tooltip: String,
    action: () -> Unit,
): JButton =
    JButton(icon).apply {
        toolTipText = tooltip
        accessibleContext.accessibleName = tooltip
        putClientProperty("JButton.buttonType", "toolBarButton")
        isContentAreaFilled = false
        isBorderPainted = false
        preferredSize = JBUI.size(22, 22)
        keyboardReachable()
        showFocusRing()
        addActionListener { action() }
    }

private fun countNormalizedLines(normalized: String): Int {
    if (normalized.isEmpty()) return 1
    val raw = normalized.split('\n')
    val effective = if (normalized.endsWith('\n') && raw.lastOrNull()?.isEmpty() == true) raw.dropLast(1) else raw
    return effective.size.coerceAtLeast(1)
}

private const val SOURCE_SNIPPET_CONTEXT_LINES = 8
private val CARD_BG = JBColor(Color(0xFA, 0xFB, 0xFD), Color(0x2B, 0x2E, 0x33))
private val CARD_HOVER_BG = JBColor(Color(0xF3, 0xF6, 0xFB), Color(0x31, 0x35, 0x3B))
private val CARD_SELECTED_BG = JBColor(Color(0xEB, 0xF2, 0xFC), Color(0x2D, 0x37, 0x48))
private val CARD_BORDER = JBColor(Color(0xDC, 0xE2, 0xEC), Color(0x3F, 0x44, 0x4D))
private val CARD_DIVIDER = JBColor(Color(0xE8, 0xEC, 0xF2), Color(0x38, 0x3D, 0x45))
private val TAB_HOVER_BG = JBColor(Color(0xE9, 0xEE, 0xF6), Color(0x39, 0x3E, 0x46))
private val ACTIVE_ACCENT = JBColor(Color(0x2B, 0x6C, 0xD4), Color(0x6B, 0xA4, 0xF8))
private val KIND_PILL_BG = JBColor(Color(0xE8, 0xEF, 0xFA), Color(0x32, 0x3B, 0x4A))
private val KIND_PILL_FG = JBColor(Color(0x24, 0x4E, 0x91), Color(0xA6, 0xC4, 0xF2))
private val DIFF_PILL_BG = JBColor(Color(0xE5, 0xF4, 0xE7), Color(0x2A, 0x41, 0x2E))
private val DIFF_PILL_FG = JBColor(Color(0x25, 0x6D, 0x2B), Color(0x82, 0xCE, 0x86))
private val SOURCE_HIGHLIGHT_BG = JBColor(Color(0xFF, 0xD5, 0x4F, 190), Color(0x6B, 0x54, 0x1E, 210))
