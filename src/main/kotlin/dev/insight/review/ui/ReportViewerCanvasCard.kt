package dev.insight.review.ui

import com.intellij.diff.DiffManager
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.chat.openReportSelectionChat
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.prepareContextPicker
import dev.insight.core.ProjectPaths
import dev.insight.core.readSynchronously
import dev.insight.diff.ReviewDiffSession
import dev.insight.diff.createDiffRequest
import dev.insight.diff.showDiffLines
import dev.insight.linkedtext.ReferencedFile
import dev.insight.linkedtext.RenderedReport
import dev.insight.linkedtext.findReportSourceFile
import dev.insight.linkedtext.isMarkdownFileName
import dev.insight.linkedtext.looksLikeMarkdown
import dev.insight.linkedtext.openReportFile
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.EvidenceLine
import dev.insight.review.LineSide
import dev.insight.review.LineTrace
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryNode
import dev.insight.ui.firstFocus
import dev.insight.ui.installContextKeys
import dev.insight.ui.onThemeChange
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.KeyboardFocusManager
import java.awt.datatransfer.DataFlavor
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

private val LOG = logger<ReportViewerCanvasCard>()

/** Scale factor applied to the IDE label font for Report viewer reading prose and code. */
internal const val REPORT_TEXT_FONT_SCALE = 1.2f

/** Report text is 20% larger than standard IDE labels for comfortable reading. */
internal fun Font.forReportText(): Font = deriveFont(size2D * REPORT_TEXT_FONT_SCALE)

/** The review data supplied to [ReportViewerCanvasCard]. */
internal data class ReportViewerCard(
    val reviewFiles: List<ReviewSource>,
    val summaryTree: ReviewSummaryTree?,
    val revision: Int = 0,
)

/** What report the viewer currently displays. */
internal sealed interface ReportSource {
    val label: String
    val reportFileDir: String?
    val isMarkdownHint: Boolean

    data class ProjectFile(
        val path: String,
        val absolutePath: String? = null,
    ) : ReportSource {
        override val label: String get() = path
        override val reportFileDir: String get() = path.substringBeforeLast('/', "")
        override val isMarkdownHint: Boolean get() = isMarkdownFileName(path)
    }

    data class ExternalFile(
        val file: VirtualFile,
        val displayName: String = file.name,
    ) : ReportSource {
        override val label: String get() = displayName
        override val reportFileDir: String? get() = null
        override val isMarkdownHint: Boolean get() = isMarkdownFileName(displayName)
    }

    data class PastedText(
        override val label: String,
        val text: String,
    ) : ReportSource {
        override val reportFileDir: String? get() = null
        override val isMarkdownHint: Boolean get() = looksLikeMarkdown(text)
    }
}

/** Persistent per-tab state of the Report viewer across canvas rebuilds. */
internal class ReportViewerState {
    var source: ReportSource? = null
    var rawTextOverride: Boolean? = null
    var scroll: Int = 0
    var fileFilter: String = ""
    var reportFiles: List<String> = emptyList()
    var rendered: RenderedReport? = null
    var rawContent: String? = null
    var rawContentSource: ReportSource? = null
    var errorMessage: String? = null
    var noticeMessage: String? = null
    var loading: Boolean = false
    var indexLoaded: Boolean = false
}

/**
 * Shared Markdown and plain-text report viewer hosted on [NoteCanvas] for both Code Review and Diff Review.
 * Resolves project file paths, directories, line ranges, and contextual line mentions into clickable links with
 * full [dev.insight.context.showContextPicker] support.
 */
internal class ReportViewerCanvasCard(
    private val vocabulary: ReviewVocabulary,
    private val refresh: () -> Unit,
    private val close: (() -> Unit)? = null,
    private val project: Project? = null,
    private val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    private val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    private val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    private val summaryActions: ContextSummaryActions? = null,
) : Disposable {
    val view = ReportViewerState()

    private val reportScope = lazy { uiCoroutineScope(project) }
    private val scope by reportScope
    private var disposed = false
    private var currentCard: JPanel? = null
    internal var navigation: ReportViewerNavigation? = null
        private set
    private var pendingFocusTarget: String? = null
    private var pendingFilterCaret: Int? = null
    private val loader =
        ReportLoader(
            view,
            ProjectReportSourceAccess(project),
            scope = { scope },
            failed = {
                pendingFocusTarget = null
                pendingFilterCaret = null
                refreshIfShowing()
            },
            changed = ::refreshIfShowing,
        )
    private val contextHost = AtomsContextHost(openOnCanvas, openOnWall, reviewDestinations, summaryActions)
    private val linkActions =
        ReportLinkActions(
            project,
            vocabulary,
            contextHost,
            scope = { scope },
            index = { loader.index },
            notice = { message ->
                view.noticeMessage = message
                refreshIfShowing()
            },
            openDiff = ::openReviewFileDiff,
        )
    private val reader =
        ReportReader(
            project,
            view,
            loader,
            linkActions,
            contextHost,
            openChat = { proj, excerpt -> if (!disposed) openReportSelectionChat(proj, excerpt, this) },
            focusReloaded = { pendingFocusTarget = REPORT_VIEWER_PANE_NAME },
        )

    init {
        // Report HTML embeds theme colors as CSS, so re-render after a theme switch.
        onThemeChange(this) { loader.rerender() }
    }

    fun installNavigation(
        card: JPanel,
        page: JScrollPane,
        host: JComponent,
    ) {
        if (card === currentCard) navigation?.install(page, host)
    }

    fun update(content: ReportViewerCard?) {
        if (content == null) {
            navigation?.dispose()
            navigation = null
            pendingFocusTarget = null
            pendingFilterCaret = null
            currentCard = null
            reader.forgetHover()
            loader.release()
            return
        }
        loader.contentChanged(content)
    }

    fun card(content: ReportViewerCard): JPanel {
        captureFocusIfNeeded()
        loader.prepare(content)

        val card =
            JPanel(BorderLayout()).apply {
                firstFocus { findReportViewerFocusTarget(this) }
                background = UIUtil.getListBackground()
                border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
            }
        val statusLabel =
            JLabel(view.statusText()).apply {
                name = "report-viewer-status"
                font = JBFont.small()
                foreground = if (view.noticeMessage != null) UIUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
                border = JBUI.Borders.empty(4, 10)
            }

        card.add(buildToolbar(), BorderLayout.NORTH)
        val center =
            if (view.source == null) {
                buildEmptyState()
            } else {
                buildReaderBody(card, content, statusLabel)
            }
        card.add(center, BorderLayout.CENTER)
        card.add(statusLabel, BorderLayout.SOUTH)

        val bodyScroll =
            (center as? JScrollPane)?.takeIf {
                it.name == REPORT_VIEWER_SCROLL_NAME || it.name == REPORT_VIEWER_FILE_LIST_SCROLL_NAME
            } ?: (center as? Container)?.let { container ->
                findDescendant<JScrollPane>(container) {
                    it.name == REPORT_VIEWER_SCROLL_NAME || it.name == REPORT_VIEWER_FILE_LIST_SCROLL_NAME
                }
            }
        val pane =
            (center as? Container)?.let { container ->
                findDescendant<JEditorPane>(container) { it.name == REPORT_VIEWER_PANE_NAME }
            }
        navigation?.dispose()
        navigation = ReportViewerNavigation(card, bodyScroll, pane)
        currentCard = card

        val targetName = pendingFocusTarget
        if (targetName != null) {
            val target = findDescendant<JComponent>(card) { it.name == targetName }
            if (target != null) {
                val restoreCaret = pendingFilterCaret
                pendingFocusTarget = null
                pendingFilterCaret = null
                SwingUtilities.invokeLater {
                    if (currentCard !== card || !target.isShowing) return@invokeLater
                    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                    val scope = navigation?.scopeRoot ?: card
                    val insideScope = owner == null || owner === scope || SwingUtilities.isDescendingFrom(owner, scope)
                    if (insideScope) {
                        target.requestFocusInWindow()
                        if (target is JBTextField && restoreCaret != null) {
                            target.caretPosition = restoreCaret.coerceIn(0, target.document.length)
                        }
                    }
                }
            }
        }
        return card
    }

    /** Opens a project-relative `.md`, `.txt`, or `.log` file in the report viewer. */
    fun openProjectFile(relativePath: String) {
        reader.forgetEdits()
        val clean = relativePath.trim().replace('\\', '/').trimStart('/')
        val abs = loader.index?.absolutePathFor(clean)
        view.source = ReportSource.ProjectFile(clean, abs)
        view.rawTextOverride = null
        view.scroll = 0
        view.rendered = null
        view.rawContent = null
        view.rawContentSource = null
        view.errorMessage = null
        view.noticeMessage = null
        pendingFocusTarget = REPORT_VIEWER_PANE_NAME
        pendingFilterCaret = null
        loader.load()
    }

    /** Opens any IDE [VirtualFile] (inside or outside the project) in the report viewer. */
    fun openVirtualFile(file: VirtualFile) {
        reader.forgetEdits()
        val proj = project
        val indexedRel = loader.index?.pathForAbsolute(file.path)
        val rel =
            indexedRel ?: if (proj != null) {
                readSynchronously {
                    val candidate = ProjectPaths.relative(proj, file.path)
                    if (candidate != file.path && findReportSourceFile(proj, candidate, file.path) != null) candidate else null
                }
            } else {
                null
            }
        view.source = if (rel != null) ReportSource.ProjectFile(rel, file.path) else ReportSource.ExternalFile(file)
        view.rawTextOverride = null
        view.scroll = 0
        view.rendered = null
        view.rawContent = null
        view.rawContentSource = null
        view.errorMessage = null
        view.noticeMessage = null
        pendingFocusTarget = REPORT_VIEWER_PANE_NAME
        pendingFilterCaret = null
        loader.load()
    }

    /** Renders pasted report [text] directly against the current project index. */
    fun loadPastedText(
        text: String,
        label: String = "Pasted report",
    ) {
        reader.forgetEdits()
        val src = ReportSource.PastedText(label, text)
        view.source = src
        view.rawTextOverride = null
        view.scroll = 0
        view.rendered = null
        view.errorMessage = null
        view.noticeMessage = null
        view.rawContent = text
        view.rawContentSource = src
        pendingFocusTarget = REPORT_VIEWER_PANE_NAME
        pendingFilterCaret = null
        loader.show(text)
    }

    /** Reloads the project index and re-renders the active report. */
    fun reload() {
        reader.forgetEdits()
        view.noticeMessage = null
        if (view.source != null) {
            pendingFocusTarget = REPORT_VIEWER_PANE_NAME
            pendingFilterCaret = null
        }
        loader.reload()
    }

    /** Toggles between Markdown HTML rendering and numbered plain-text rendering. */
    fun setRawTextMode(raw: Boolean) {
        view.rawTextOverride = raw
        view.scroll = 0
        view.noticeMessage = null
        if (view.source != null) {
            pendingFocusTarget = REPORT_VIEWER_PANE_NAME
            pendingFilterCaret = null
        }
        loader.showAgain()
    }

    private fun isRawMode(): Boolean = isRawReportMode(view.rawTextOverride, view.source, view.rawContent)

    private fun buildToolbar(): JComponent {
        val model = DefaultComboBoxModel<String>()
        val activeSource = view.source
        if (activeSource == null) {
            model.addElement(SELECT_REPORT_ITEM)
        }
        val knownFiles = view.reportFiles
        for (path in knownFiles) model.addElement(path)
        if (activeSource != null && activeSource.label !in knownFiles) {
            model.insertElementAt(activeSource.label, 0)
        }

        var updating = true
        val selector =
            ComboBox(model).apply {
                name = "report-viewer-file-selector"
                font = JBFont.small()
                preferredSize = Dimension(JBUI.scale(260), preferredSize.height)
                selectedItem = activeSource?.label ?: SELECT_REPORT_ITEM
                toolTipText = "Choose a Markdown, text, or log file in the project"
                addActionListener {
                    if (updating) return@addActionListener
                    val chosen = selectedItem as? String ?: return@addActionListener
                    if (chosen != SELECT_REPORT_ITEM && chosen != view.source?.label && chosen in view.reportFiles) {
                        openProjectFile(chosen)
                    }
                }
            }
        updating = false

        val openBtn =
            JButton("Open file…").apply {
                name = "report-viewer-open-file"
                font = JBFont.small()
                toolTipText = "Open any .md, .txt, or .log file from disk"
                addActionListener { chooseExternalFile() }
            }
        val pasteBtn =
            JButton("Paste").apply {
                name = "report-viewer-paste"
                font = JBFont.small()
                toolTipText = "Render report text from the clipboard with smart project links"
                addActionListener { pasteFromClipboard() }
            }
        val reloadBtn =
            JButton("Reload").apply {
                name = "report-viewer-reload"
                font = JBFont.small()
                toolTipText = "Refresh project files and re-read the current report"
                addActionListener { reload() }
            }
        val rawToggle =
            JBCheckBox("Raw text", isRawMode()).apply {
                name = "report-viewer-raw-toggle"
                isOpaque = false
                font = JBFont.small()
                isEnabled = view.source != null
                toolTipText = "Switch between formatted Markdown and numbered plain text (links stay active)"
                addActionListener { setRawTextMode(isSelected) }
            }

        val left =
            JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(selector)
                add(openBtn)
                add(pasteBtn)
                add(reloadBtn)
                add(rawToggle)
                view.rendered?.referencedFiles?.takeIf { it.isNotEmpty() }?.let { refs ->
                    add(buildReferencedFilesButton(refs))
                }
            }

        return JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            name = "report-viewer-toolbar"
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 10))
            add(left, BorderLayout.CENTER)
            close?.let { remove ->
                val closeBtn =
                    InplaceButton(IconButton("Close report viewer", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) {
                        remove()
                    }.apply { cursor = Cursor.getDefaultCursor() }
                add(closeBtn, BorderLayout.EAST)
            }
        }
    }

    /**
     * Gives the file rows of [list] a Context menu on right click and the menu key, and the Context picker on its shortcut, for
     * the project file [pathOf] names. [owner] shows the picker, [beforeShow] runs first, as when the list is in a popup that closes.
     */
    private fun installFileRowContext(
        list: JList<*>,
        owner: JComponent,
        pathOf: (Any?) -> String?,
        beforeShow: () -> Unit = {},
    ) {
        val proj = project ?: return

        fun pick(at: RelativePoint) {
            val path = pathOf(list.selectedValue) ?: return
            beforeShow()
            prepareContextPicker(proj, owner, RelativePoint(at.screenPoint), linkActions.filePick(path, loader.content))
        }

        fun menu(at: RelativePoint) {
            if (pathOf(list.selectedValue) == null) return
            JPopupMenu()
                .apply {
                    add(
                        JMenuItem(InsightBundle.message("action.Insight.PickContext.text")).apply {
                            name = "report-file-action:Context"
                            addActionListener { pick(at) }
                        },
                    )
                }.show(at.component, at.point.x, at.point.y)
        }
        list.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = popup(e)

                override fun mouseReleased(e: MouseEvent) = popup(e)

                private fun popup(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    val index = list.locationToIndex(e.point)
                    if (index < 0 || list.getCellBounds(index, index)?.contains(e.point) != true) return
                    list.selectedIndex = index
                    e.consume()
                    menu(RelativePoint(e))
                }
            },
        )
        installContextKeys(
            list,
            focusedBounds = { list.selectedIndex.takeIf { it >= 0 }?.let { list.getCellBounds(it, it) } },
            showMenu = ::menu,
            showPicker = ::pick,
        )
    }

    private fun buildReferencedFilesButton(refs: List<ReferencedFile>): JButton {
        val btn =
            JButton("Files (${refs.size})").apply {
                name = "report-viewer-referenced-files"
                font = JBFont.small()
                toolTipText = "Jump to any project file referenced in this report"
            }
        btn.addActionListener {
            val proj = project ?: return@addActionListener

            data class RefEntry(
                val ref: ReferencedFile,
            ) {
                override fun toString(): String {
                    val scopeTag =
                        if (ref.inReviewScope) {
                            if (vocabulary == ReviewVocabulary.DIFF) " · in diff" else " · in scope"
                        } else {
                            ""
                        }
                    val count = if (ref.mentions == 1) "1 link" else "${ref.mentions} links"
                    return "${ref.path} ($count$scopeTag)"
                }
            }
            JBPopupFactory
                .getInstance()
                .createPopupChooserBuilder(refs.map(::RefEntry))
                .setTitle("Referenced project files (${refs.size})")
                .setItemChosenCallback { chosen ->
                    openReportFile(proj, chosen.ref.path, null, absolutePath = loader.index?.absolutePathFor(chosen.ref.path))
                }.createPopup()
                .also { popup ->
                    val rows = UIUtil.findComponentOfType(popup.content, JList::class.java) ?: return@also
                    installFileRowContext(
                        rows,
                        btn,
                        pathOf = { (it as? RefEntry)?.ref?.path },
                        beforeShow = { popup.cancel() },
                    )
                }.showUnderneathOf(btn)
        }
        return btn
    }

    private fun buildEmptyState(): JComponent {
        val listModel = DefaultListModel<String>()
        val list =
            JBList(listModel).apply {
                name = REPORT_VIEWER_FILE_LIST_NAME
                selectionMode = ListSelectionModel.SINGLE_SELECTION
                emptyText.text = reportFileListEmptyText(view.indexLoaded, view.reportFiles.isNotEmpty())
            }

        fun refillList(query: String) {
            val previous = list.selectedValue
            listModel.clear()
            val matches = filterReportFiles(view.reportFiles, query)
            matches.forEach(listModel::addElement)
            if (!listModel.isEmpty) {
                val idx = reportFileSelectionIndex(matches, previous)
                list.selectedIndex = idx
                list.ensureIndexIsVisible(idx)
            }
        }
        refillList(view.fileFilter)

        fun openSelectedReport() {
            val target = list.selectedValue ?: if (!listModel.isEmpty) listModel.getElementAt(0) else null
            target?.let(::openProjectFile)
        }

        val filterField =
            JBTextField(view.fileFilter).apply {
                name = REPORT_VIEWER_FILTER_NAME
                emptyText.text = "Filter project .md, .txt, and .log files…"
                document.addDocumentListener(
                    object : DocumentAdapter() {
                        override fun textChanged(e: DocumentEvent) {
                            view.fileFilter = text
                            refillList(text)
                        }
                    },
                )
            }

        installFileRowContext(list, list, pathOf = { it as? String })
        list.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount >= 2 && SwingUtilities.isLeftMouseButton(e)) {
                        openSelectedReport()
                    }
                }
            },
        )
        list.addKeyListener(
            object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (e.keyCode == KeyEvent.VK_ENTER && e.modifiersEx == 0) {
                        openSelectedReport()
                        e.consume()
                    }
                }
            },
        )
        installFilterListNavigation(filterField, list, ::openSelectedReport)

        val header =
            JPanel(VerticalLayout(JBUI.scale(6))).apply {
                isOpaque = false
                border = JBUI.Borders.empty(12, 16, 8, 16)
                add(JLabel("Report viewer").apply { font = JBFont.label().asBold().biggerOn(2f) })
                add(
                    JLabel(
                        "Read Markdown or plain-text agent reports with smart clickable project paths, line links, and Context Picker support.",
                    ).apply {
                        foreground = UIUtil.getContextHelpForeground()
                    },
                )
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        add(JButton("Open file…").apply { addActionListener { chooseExternalFile() } })
                        add(JButton("Paste from clipboard").apply { addActionListener { pasteFromClipboard() } })
                    },
                )
            }

        val browser =
            JPanel(BorderLayout(0, JBUI.scale(6))).apply {
                isOpaque = false
                border = JBUI.Borders.empty(0, 16, 12, 16)
                add(filterField, BorderLayout.NORTH)
                add(
                    JBScrollPane(list).apply {
                        name = REPORT_VIEWER_FILE_LIST_SCROLL_NAME
                        verticalScrollBar.unitIncrement = JBUI.scale(16)
                        horizontalScrollBar.unitIncrement = JBUI.scale(16)
                        preferredSize = Dimension(JBUI.scale(740), JBUI.scale(420))
                    },
                    BorderLayout.CENTER,
                )
            }

        return JPanel(BorderLayout()).apply {
            isOpaque = false
            add(header, BorderLayout.NORTH)
            add(browser, BorderLayout.CENTER)
        }
    }

    private fun buildReaderBody(
        card: JPanel,
        content: ReportViewerCard,
        statusLabel: JLabel,
    ): JComponent {
        val error = view.errorMessage
        if (error != null) {
            return JPanel(VerticalLayout(JBUI.scale(8))).apply {
                isOpaque = false
                border = JBUI.Borders.empty(16)
                add(JLabel(error).apply { foreground = UIUtil.getErrorForeground() })
                add(
                    JButton("Back to file list").apply {
                        addActionListener {
                            view.source = null
                            view.rendered = null
                            view.rawContent = null
                            view.rawContentSource = null
                            view.errorMessage = null
                            view.noticeMessage = null
                            pendingFocusTarget = REPORT_VIEWER_FILTER_NAME
                            pendingFilterCaret = null
                            refreshIfShowing()
                        }
                    },
                )
            }
        }

        val rendered = view.rendered
        if (rendered == null) {
            return JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(16)
                add(
                    JLabel(if (view.loading) "Loading report…" else "Preparing report…").apply {
                        foreground = UIUtil.getContextHelpForeground()
                    },
                    BorderLayout.NORTH,
                )
            }
        }

        return reader.open(rendered, content, statusLabel) { currentCard === card }
    }

    private fun openReviewFileDiff(
        proj: Project,
        file: ReviewFile,
        lines: IntRange?,
        content: ReportViewerCard,
    ) {
        val allDiffs = content.reviewFiles.filterIsInstance<ReviewFile>()
        val sessionProvider: (() -> ReviewDiffSession?)? =
            openOnWall?.let { wall ->
                {
                    ReviewDiffSession(
                        allDiffs,
                        { selected, title -> wall(selected, title) },
                        reviewDestinations(),
                        summaryActions,
                        openCanvas =
                            openOnCanvas?.let { open ->
                                { source, line -> open(fileContextNode(source, line?.let { it..it })) }
                            },
                    )
                }
            }
        if (lines != null && file.before != null && file.after != null) {
            val evidence = lines.take(2_000).map { EvidenceLine(LineSide.AFTER, it, "", ' ', diff = true) }
            showDiffLines(proj, file, LineTrace(file.path, file.path, "", emptyList(), evidence), sessionProvider)
        } else {
            DiffManager.getInstance().showDiff(proj, createDiffRequest(proj, file, sessionProvider))
        }
    }

    private fun chooseExternalFile() {
        val proj = project
        val descriptor =
            FileChooserDescriptor(true, false, false, false, false, false)
                .withTitle("Open Markdown or Text Report")
                .withDescription("Choose a Markdown, text, or log file to view with smart project links")
        val initial = proj?.guessProjectDir()
        FileChooser.chooseFile(descriptor, proj, initial)?.let(::openVirtualFile)
    }

    internal fun pasteFromClipboard() {
        val text = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)
        if (text.isNullOrBlank()) {
            view.noticeMessage = "Clipboard does not contain text."
            refreshIfShowing()
            return
        }
        loadPastedText(text)
    }

    private fun captureFocusIfNeeded() {
        if (pendingFocusTarget != null) return
        val card = currentCard ?: return
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return
        if (owner !== card && !SwingUtilities.isDescendingFrom(owner, card)) return
        when (owner.name) {
            REPORT_VIEWER_PANE_NAME, REPORT_VIEWER_FILE_LIST_NAME -> {
                pendingFocusTarget = owner.name
                pendingFilterCaret = null
            }
            REPORT_VIEWER_FILTER_NAME -> {
                pendingFocusTarget = owner.name
                pendingFilterCaret = (owner as? JBTextField)?.caretPosition
            }
        }
    }

    private fun refreshIfShowing() {
        if (!disposed && currentCard != null) {
            captureFocusIfNeeded()
            refresh()
        }
    }

    override fun dispose() {
        disposed = true
        loader.dispose()
        if (reportScope.isInitialized()) scope.cancel()
        navigation?.dispose()
        navigation = null
        currentCard = null
    }

    private companion object {
        const val SELECT_REPORT_ITEM = "Select project report…"
    }
}
