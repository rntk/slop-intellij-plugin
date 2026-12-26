package dev.insight.diff.walk.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.JBSplitter
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.WalkCanvasView
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.WalkStepKind
import dev.insight.diff.walk.Walkthrough
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.model.ReviewFile
import dev.insight.review.FileSummaries
import dev.insight.review.WallChatText
import dev.insight.review.WallLine
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.review.wall.WallChatDock
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.ui.accessibleAs
import dev.insight.ui.keyboardReachable
import dev.insight.ui.showFocusRing
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import kotlin.math.roundToInt

/**
 * What the Walkthrough page shows: [walkthrough] of [files] (all pending before a run), whether a run is [running] with its
 * [progress] line, a [message] such as a missing model, and whether a run can start ([canRun]). [built] is false while the
 * walkthrough is only the pending preview of every hunk.
 */
internal data class WalkthroughContent(
    val walkthrough: Walkthrough,
    val files: List<ReviewFile>,
    val running: Boolean = false,
    val progress: String? = null,
    val message: String? = null,
    val canRun: Boolean = true,
    val built: Boolean = false,
    /** The walkthroughs the reader can switch between: the whole change first, then scoped picks. One choice hides the selector. */
    val runs: List<WalkRunChoice> = emptyList(),
    /** File summaries available for the walkthrough's files, including those being written. */
    val summaries: FileSummaries = FileSummaries(),
)

/** A walkthrough the page can show: the whole change when [key] is null, else the scoped pick with that [WalkScope] key. */
internal data class WalkRunChoice(
    val key: String?,
    val label: String,
) {
    override fun toString() = label

    companion object {
        val WHOLE_CHANGE = WalkRunChoice(null, "Whole change")
    }
}

/** What the page asks its review to do. */
internal class WalkthroughActions(
    /** Starts a run of the shown walkthrough (the whole change or its scoped pick) with an optional reviewer focus. */
    val run: (focus: String?) -> Unit = {},
    val stop: () -> Unit = {},
    /** Shows another walkthrough: the whole change for null, else a scoped one by key. */
    val selectRun: (key: String?) -> Unit = {},
    /** Forgets a scoped walkthrough by key. */
    val removeRun: (key: String) -> Unit = {},
    /** Opens the native diff of a file, at a double-clicked row when there is one. */
    val openDiff: (ReviewFile, WallLine?) -> Unit = { _, _ -> },
    val showContext: ((ReviewFile, WalkHunk, WallLine?, RelativePoint) -> Unit)? = null,
    /** Shows Context for an arrow ending at [target] hunk in the first file, with the [source] hunk's file as a further candidate. */
    val showEdgeContext: ((ReviewFile, WalkHunk, WallLine?, ReviewFile, RelativePoint) -> Unit)? = null,
    /**
     * The page's chats: by hunk id about one card and the hunks linked to it, and under [WALL_CANVAS_CHAT] about every card on
     * the canvas; null leaves the page without chats.
     */
    val chats: WallChats? = null,
    /** Requests a file summary when a hunk's file has none; true when it is being written. */
    val summarize: ((path: String) -> Boolean)? = null,
    /** Whether a summary can be requested for [path]. */
    val canSummarize: ((path: String) -> Boolean)? = null,
)

/**
 * The Walkthrough page: a header with the run controls, coverage bar and warnings; the steps and their hunks on the left;
 * and on the right a [WalkCanvas] of the hunks the reader opened, with a trail from the step's root to the focused card.
 * One page lives for the review, so a run's updates and canvas rebuilds keep its cards, pan and zoom.
 */
internal class WalkthroughPage(
    private val project: Project?,
    private val scope: CoroutineScope?,
    private val actions: WalkthroughActions,
) : Disposable {
    private var content = WalkthroughContent(Walkthrough(emptyList()), emptyList())
    private var files: Map<String, ReviewFile> = emptyMap()
    private var selectedStep: String? = null

    internal val canvas: WalkCanvas =
        WalkCanvas(
            project,
            WalkCanvasActions(
                openDiff = { hunk, line -> files[hunk.path]?.let { actions.openDiff(it, line) } },
                focusChanged = { focusChanged(it) },
                boardChanged = {
                    steps.boardChanged()
                    refreshSummariesLink()
                },
                zoomChanged = { zoomLabel.text = "${(it * 100).roundToInt()}%" },
                showContext =
                    actions.showContext?.let { show ->
                        { hunk, line, point -> files[hunk.path]?.let { show(it, hunk, line, point) } }
                    },
                showEdgeContext =
                    actions.showEdgeContext?.let { show ->
                        { target, source, point ->
                            val targetFile = files[target.path]
                            val sourceFile = files[source.path]
                            if (targetFile != null &&
                                sourceFile != null
                            ) {
                                show(targetFile, target, canvas.firstChangedRow(target), sourceFile, point)
                            }
                        }
                    },
                toggleChat = actions.chats?.let { { hunkId -> toggleChat(hunkId) } },
                chatMark = { hunkId ->
                    val chats = actions.chats
                    if (chats == null) {
                        WalkChatMark()
                    } else {
                        WalkChatMark(open = chatDock.shownKey == hunkId, started = chats.hasConversation(hunkId), busy = chats.busy(hunkId))
                    }
                },
                summarize = actions.summarize,
                canSummarize = actions.canSummarize,
                summaryChanged = ::refreshSummariesLink,
            ),
        )

    private val chatTitle =
        JLabel().apply {
            name = "walkthrough-chat-title"
            font = JBFont.label().asBold()
            border =
                JBUI.Borders.empty(4, 8, 0, 8)
        }
    private val canvasSplit = JBSplitter(false, 0.62f).apply { firstComponent = canvas }

    /** The chats beside the canvas, by the key [toggleChat] takes. */
    private val chatDock: WallChatDock =
        WallChatDock(
            JPanel().apply { name = "walkthrough-chat-dock" },
            header = chatTitle,
            split = canvasSplit,
            onClose = ::hideChat,
        )
    internal val summariesLink: JLabel =
        smallButton("Summaries", "Show the summary of every card whose file has one above its diff") {
            canvas.toggleAllSummaries()
        }.apply {
            name = "walkthrough-summaries"
            isVisible = false
        }
    private val canvasChatLink: JLabel? =
        actions.chats?.let {
            smallButton(CANVAS_CHAT_SHOW, "Chat about every card on the canvas, its steps and links") { toggleChat(WALL_CANVAS_CHAT) }
                .apply { name = "walkthrough-canvas-chat" }
        }
    private val chatSubscription = actions.chats?.subscribe { canvas.repaint() }

    private val build =
        JButton("Build walkthrough", AllIcons.Actions.Execute).apply {
            name = "walkthrough-build"
            toolTipText = "Ask the assistant to walk the change: what caused each change and what it leads to"
            addActionListener { actions.run(focusField.text.trim().ifEmpty { null }) }
        }
    private val stop =
        JButton("Stop", AllIcons.Actions.Suspend).apply {
            name = "walkthrough-stop"
            toolTipText = "Stop the run; what it reached stays, the rest is listed as not linked"
            addActionListener { actions.stop() }
        }

    /** Set while [show] fills [runSelector], so its own updates are not taken as the reader's choice. */
    private var fillingRuns = false
    internal val runSelector =
        ComboBox<WalkRunChoice>().apply {
            name = "walkthrough-run"
            accessibleAs("Walkthrough run")
            toolTipText = "Show the walkthrough of the whole change or of one picked part (Walkthrough in the context picker)"
            isVisible = false
            addActionListener { if (!fillingRuns) (selectedItem as? WalkRunChoice)?.let { actions.selectRun(it.key) } }
        }
    private val removeRun =
        smallButton("Close", "Forget this scoped walkthrough and show the whole change") {
            content.walkthrough.scope?.let { actions.removeRun(it.key) }
        }.apply {
            name = "walkthrough-run-close"
            isVisible = false
        }
    private val focusField =
        JBTextField(18).apply {
            name = "walkthrough-focus"
            accessibleAs("Walkthrough focus")
            emptyText.text = "Optional focus, e.g. error handling"
            toolTipText = "What the assistant should pay most attention to"
        }
    internal val progressLabel =
        JLabel().apply {
            name = "walkthrough-progress"
            foreground = UIUtil.getContextHelpForeground()
        }
    internal val steps: WalkStepList =
        WalkStepList(
            walkthrough = { content.walkthrough },
            onCanvas = { canvas.board.cards.mapTo(HashSet()) { it.ref } },
            activate = ::activate,
            showMenu = ::showContextMenu,
            showPicker = ::showContextPicker,
        )
    internal val coverageBar = WalkCoverageBar { status -> steps.filter.selectedItem = WalkListFilter.of(status) }
    private val coverageLabel =
        JLabel().apply {
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }
    internal val messageLabel =
        JLabel().apply {
            name = "walkthrough-message"
            isVisible = false
        }

    init {
        focusField.addActionListener { if (build.isEnabled) build.doClick() }
    }

    private fun showContextPicker(
        hunk: WalkHunk,
        at: RelativePoint,
    ) {
        val show = actions.showContext ?: return
        val file = files[hunk.path] ?: return
        show(file, hunk, canvas.firstChangedRow(hunk), at)
    }

    /** A popup of [hunk]'s Context… at [at] in [owner], for lists and crumbs that have no menu of their own. */
    private fun showContextMenu(
        owner: java.awt.Component,
        at: Point,
        hunk: WalkHunk?,
    ) {
        if (hunk == null || actions.showContext == null || files[hunk.path] == null) return
        val menu = JPopupMenu()
        menu.add(
            JMenuItem(InsightBundle.message("action.Insight.PickContext.text")).apply {
                name = "walkthrough-action:Context"
                addActionListener { showContextPicker(hunk, RelativePoint(owner, at)) }
            },
        )
        menu.show(owner, at.x, at.y)
    }

    private val explanation: JEditorPane =
        (
            if (project != null && scope != null) {
                LinkedTextPane(project, scope)
            } else {
                JEditorPane().apply {
                    editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
                    isEditable = false
                    isOpaque = false
                }
            }
        ).apply {
            name =
                "walkthrough-explanation"
        }
    private val explanationTitle =
        JLabel().apply {
            font = JBFont.label().asBold()
            border = JBUI.Borders.empty(6, 6, 2, 6)
        }
    private val explanationPanel =
        JPanel(BorderLayout()).apply {
            isVisible = false
            add(explanationTitle, BorderLayout.NORTH)
            add(
                JBScrollPane(explanation).apply {
                    border = JBUI.Borders.empty(0, 6, 6, 6)
                    preferredSize =
                        Dimension(JBUI.scale(200), JBUI.scale(170))
                },
                BorderLayout.CENTER,
            )
        }
    internal val trail = WalkTrail(reveal = ::revealFromTrail, showMenu = ::showContextMenu)
    private val zoomLabel: JLabel =
        JLabel("100%").apply {
            font = JBFont.small()
            toolTipText = "Reset zoom (0)"
            accessibleAs("Zoom level", "Press Enter or Space to reset zoom to 100%")
            keyboardReachable()
            showFocusRing()
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) = canvas.zoomTo(1.0)
                },
            )
            for (key in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE)) {
                val id = "walkthrough-zoom-reset-$key"
                getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
                actionMap.put(
                    id,
                    object : AbstractAction() {
                        override fun actionPerformed(e: java.awt.event.ActionEvent) = canvas.zoomTo(1.0)
                    },
                )
            }
        }

    val card: JPanel =
        JPanel(BorderLayout()).apply {
            name = "walkthrough"
            // Small, so the page's scroll pane hands it the whole viewport; the canvas pans on its own.
            preferredSize = Dimension(JBUI.scale(640), JBUI.scale(420))
            add(header(), BorderLayout.NORTH)
            add(
                JBSplitter(false, 0.3f).apply {
                    firstComponent = left()
                    secondComponent = right()
                },
                BorderLayout.CENTER,
            )
        }

    init {
        Disposer.register(this, canvas)
    }

    private fun header(): JComponent =
        JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(6, 8, 4, 8)
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    add(runSelector)
                    add(removeRun)
                    add(build)
                    add(focusField)
                    add(stop)
                    add(progressLabel)
                    alignmentX = 0f
                },
            )
            add(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    border = JBUI.Borders.emptyTop(6)
                    add(coverageBar, BorderLayout.CENTER)
                    add(coverageLabel, BorderLayout.EAST)
                    alignmentX = 0f
                },
            )
            add(
                messageLabel.apply {
                    border = JBUI.Borders.emptyTop(4)
                    alignmentX = 0f
                },
            )
        }

    private fun left(): JComponent =
        JPanel(BorderLayout()).apply {
            add(steps, BorderLayout.CENTER)
            add(explanationPanel, BorderLayout.SOUTH)
        }

    private fun right(): JComponent =
        JPanel(BorderLayout()).apply {
            add(
                JPanel(BorderLayout()).apply {
                    border = JBUI.Borders.empty(2, 6)
                    add(trail, BorderLayout.CENTER)
                    add(
                        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                            isOpaque = false
                            add(smallButton("−", "Zoom out (-)") { canvas.zoomTo(canvas.zoom / WalkCanvas.KEY_ZOOM) })
                            add(zoomLabel)
                            add(smallButton("+", "Zoom in (+)") { canvas.zoomTo(canvas.zoom * WalkCanvas.KEY_ZOOM) })
                            add(smallButton("Fit", "Show every card (F)") { canvas.fit() })
                            add(smallButton("Clear", "Remove every card from the canvas") { canvas.clear() })
                            add(summariesLink)
                            canvasChatLink?.let(::add)
                        },
                        BorderLayout.EAST,
                    )
                },
                BorderLayout.NORTH,
            )
            add(canvasSplit, BorderLayout.CENTER)
        }

    private fun refreshSummariesLink() {
        summariesLink.isVisible = canvas.summarizableCards().isNotEmpty()
        if (canvas.allSummariesShown()) {
            summariesLink.text = "Hide summaries"
            summariesLink.toolTipText = "Hide the summary above every card's diff"
        } else {
            summariesLink.text = "Summaries"
            summariesLink.toolTipText = "Show the summary of every card whose file has one above its diff"
        }
    }

    /**
     * Shows the chat under [key] (a hunk id, or [WALL_CANVAS_CHAT] for the canvas's own chat) in the dock beside the canvas and
     * focuses its input, or folds the dock when that chat is the one shown.
     */
    internal fun toggleChat(key: String) {
        val chats = actions.chats ?: return
        if (chatDock.shownKey == key) {
            hideChat()
            return
        }
        val text = chatText(key)
        chatTitle.text = text.title
        chatTitle.toolTipText = text.titleTooltip
        chatDock.show(key) { close ->
            WallChatPanel(
                key,
                chats,
                text,
                "walkthrough",
                onClose = close,
                navigator = canvas.linkNavigation.textNavigator(key.takeUnless { it == WALL_CANVAS_CHAT }),
            )
        }
        canvasChatLink?.text = if (key == WALL_CANVAS_CHAT) CANVAS_CHAT_HIDE else CANVAS_CHAT_SHOW
        canvas.repaint()
    }

    private fun hideChat() {
        chatDock.hide()
        canvasChatLink?.text = CANVAS_CHAT_SHOW
        canvas.repaint()
        canvas.requestFocusInWindow()
    }

    /** The key of the chat shown beside the canvas, or null while none is; for tests. */
    internal fun shownChat(): String? = chatDock.shownKey

    /** The chat window under [key], while it is the last one shown or holds unsent text. */
    internal fun chatWindow(key: String): WallChatPanel? = chatDock.window(key)

    /** The hunk cards and step notes the canvas shows, in board order, and the focused card's hunk: what its own chat is about. */
    internal fun canvasView(): WalkCanvasView {
        val cards = canvas.board.cards
        val focused =
            canvas.board.focused
                ?.let(canvas.board::card)
                ?.takeIf { it.kind == WalkCard.Kind.HUNK }
                ?.ref
        return WalkCanvasView(
            cards.filter { it.kind == WalkCard.Kind.HUNK }.map { it.ref },
            cards.filter { it.kind == WalkCard.Kind.NOTE }.map { it.ref },
            focused,
        )
    }

    private fun chatText(key: String): WallChatText =
        if (key == WALL_CANVAS_CHAT) {
            WallChatText(
                title = "Chat about the canvas",
                titleTooltip =
                    "The walkthrough's steps and every card on the canvas, with the links between them, are in this chat's context",
                placeholder = "Ask about the changes on the canvas…",
                historyTooltip = "Earlier chats about the canvas",
                newChatTooltip = "New chat about the canvas",
            )
        } else {
            val name = content.walkthrough.hunk(key)?.let(::walkHunkName) ?: key
            WallChatText(
                title = "Chat about $name",
                titleTooltip = "This change, its steps and the changes linked to it are in this chat's context",
                placeholder = "Ask about $name and what it is linked to…",
                historyTooltip = "Earlier chats about $name",
                newChatTooltip = "New chat about $name",
            )
        }

    private fun smallButton(
        text: String,
        tooltip: String,
        run: () -> Unit,
    ) = JLabel(text).apply {
        font = JBFont.small()
        toolTipText = tooltip
        accessibleAs(text, tooltip)
        keyboardReachable()
        showFocusRing()
        foreground = UIUtil.getLabelForeground()
        border = JBUI.Borders.empty(0, 4)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) = run()
            },
        )
        for (key in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE)) {
            val id = "walkthrough-small-$text-$key"
            getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: java.awt.event.ActionEvent) = run()
                },
            )
        }
    }

    /** Shows [content] in place: the canvas keeps its cards, pan and zoom, and the list its selection and expanded steps. */
    fun show(content: WalkthroughContent) {
        val previous = this.content
        this.content = content
        files = content.files.associateBy { it.path }
        val walkthrough = content.walkthrough
        val scope = walkthrough.scope
        val switched = previous.walkthrough.scope?.key != scope?.key
        if (switched) {
            canvas.clear()
            steps.collapseAll()
            selectedStep = null
        }
        if (previous.walkthrough !== walkthrough || previous.files !== content.files) canvas.show(walkthrough, content.files)
        if (previous.summaries != content.summaries) canvas.updateSummaries(content.summaries)
        refreshSummariesLink()
        // A scoped walkthrough opens on its pick, and shows what it is linked to once a run has linked it.
        if (scope != null && (switched || (walkthrough.complete && !previous.walkthrough.complete))) {
            scope.hunks.filter { walkthrough.hunk(it) != null }.forEach {
                canvas.openHunk(it)
                canvas.openAllLinked(it)
            }
            scope.hunks.firstOrNull { walkthrough.hunk(it) != null }?.let { canvas.reveal(it) }
        }
        fillingRuns = true
        try {
            val choices = content.runs
            if ((0 until runSelector.itemCount).map(runSelector::getItemAt) != choices) {
                runSelector.removeAllItems()
                choices.forEach(runSelector::addItem)
            }
            runSelector.selectedItem = choices.firstOrNull { it.key == scope?.key }
            runSelector.isVisible = choices.size > 1
            runSelector.isEnabled = !content.running
        } finally {
            fillingRuns = false
        }
        removeRun.isVisible = scope != null && !content.running
        steps.forgetMissing()
        if (selectedStep != null && walkthrough.step(selectedStep!!) == null) selectedStep = null
        build.text =
            when {
                scope != null && content.built -> "Rebuild for this part"
                scope != null -> "Walk this part"
                content.built -> "Rebuild walkthrough"
                else -> "Build walkthrough"
            }
        build.toolTipText =
            if (scope != null) {
                "Ask the assistant what caused ${scope.label} and what it leads to, up to ${scope.hops} links away"
            } else {
                "Ask the assistant to walk the change: what caused each change and what it leads to"
            }
        build.isEnabled = content.canRun && !content.running && walkthrough.hunks.isNotEmpty()
        stop.isVisible = content.running
        focusField.isEnabled = !content.running
        progressLabel.text = content.progress.orEmpty()
        progressLabel.isVisible = !content.progress.isNullOrBlank()
        val coverage = walkthrough.coverage()
        coverageBar.coverage = coverage
        coverageLabel.text = walkCoverageText(coverage)
        val notes =
            buildList {
                content.message?.takeIf { it.isNotBlank() }?.let(::add)
                if (!content.built && !content.running && content.message == null && walkthrough.hunks.isNotEmpty()) {
                    add(
                        if (scope !=
                            null
                        ) {
                            "Not walked yet: only the picked changes are listed. Walk this part to find what caused them and what they lead to."
                        } else {
                            "Not built yet: every change is listed as pending, so you can still browse them. Build the walkthrough to link them."
                        },
                    )
                }
                addAll(walkthrough.warnings)
            }
        messageLabel.isVisible = notes.isNotEmpty()
        messageLabel.icon =
            if (walkthrough.warnings.isNotEmpty() || content.message != null) AllIcons.General.Warning else AllIcons.General.Information
        messageLabel.text = "<html>" + notes.joinToString("<br>") { StringUtil.escapeXmlEntities(it) } + "</html>"
        steps.refresh()
        showExplanation()
        trail.show(content.walkthrough, canvas.board)
    }

    /** A step row opens its root and note and folds its hunks in or out; a hunk row opens that hunk. */
    internal fun activate(row: WalkListRow) {
        when (row) {
            is WalkListRow.Group -> {
                steps.toggle(row)
                row.step?.let { step ->
                    selectedStep = step.id
                    canvas.openStep(step.id)
                }
                steps.refresh()
                showExplanation()
            }
            is WalkListRow.Hunk -> {
                val step = content.walkthrough.step(row.group)
                if (step != null) selectedStep = step.id
                if (step != null && step.rootHunk == row.hunk.id) canvas.openStep(step.id) else canvas.openHunk(row.hunk.id)
                showExplanation()
            }
        }
    }

    /** Opens [stepId] as a click on its row does. */
    internal fun openStep(stepId: String) {
        content.walkthrough
            .step(
                stepId,
            )?.let { activate(WalkListRow.Group(it.id, it.title, it.kind, it.hunks.size, it.hunks.size, false, it)) }
    }

    private fun focusChanged(cardId: String?) {
        val card = cardId?.let(canvas.board::card)
        if (card != null) {
            val step =
                if (card.kind == WalkCard.Kind.NOTE) {
                    content.walkthrough.step(card.ref)
                } else {
                    canvas.board
                        .trail(card.id)
                        .firstNotNullOfOrNull { it.step }
                        ?.let(content.walkthrough::step)
                        ?: content.walkthrough.primaryStep(card.ref)
                }
            if (step != null && step.id != selectedStep) {
                selectedStep = step.id
                showExplanation()
            }
        }
        trail.show(content.walkthrough, canvas.board)
    }

    private fun showExplanation() {
        val step = selectedStep?.let(content.walkthrough::step)
        explanationPanel.isVisible = step != null
        if (step == null) return
        explanationTitle.text = step.title
        explanationTitle.foreground =
            if (step.kind == WalkStepKind.UNLINKED) WalkCanvas.statusColor(HunkStatus.UNLINKED) else UIUtil.getLabelForeground()
        val pane = explanation
        val markdown = walkStepMarkdown(content.walkthrough, step)
        if (pane is LinkedTextPane) {
            pane.markdown = markdown
        } else {
            pane.text = "<html><body>" + StringUtil.escapeXmlEntities(markdown).replace("\n", "<br>") + "</body></html>"
        }
        explanationPanel.revalidate()
    }

    /** The crumb followed goes away with the old trail, so the canvas takes the keys. */
    private fun revealFromTrail(id: String) {
        canvas.reveal(id)
        canvas.requestFocusInWindow()
    }

    override fun dispose() {
        chatSubscription?.dispose()
        Disposer.dispose(chatDock)
    }
}

private const val CANVAS_CHAT_SHOW = "Chat"
private const val CANVAS_CHAT_HIDE = "Hide chat"
