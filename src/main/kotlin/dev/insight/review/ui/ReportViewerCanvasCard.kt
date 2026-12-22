package dev.insight.review.ui

import com.intellij.diff.DiffManager
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.ReadonlyStatusHandler
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColorUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.canvas.relativePath
import dev.insight.chat.openReportSelectionChat
import dev.insight.context.ContextPick
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReportSelectionActions
import dev.insight.context.ReviewDestination
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.core.readSynchronously
import dev.insight.diff.ReviewDiffSession
import dev.insight.diff.ReviewFile
import dev.insight.diff.createDiffRequest
import dev.insight.diff.showDiffLines
import dev.insight.links.ProjectSymbols
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolHints
import dev.insight.links.SymbolLinkNavigator
import dev.insight.links.SymbolNames
import dev.insight.review.MAX_REPORT_CHARS
import dev.insight.review.ReferencedFile
import dev.insight.review.RenderedReport
import dev.insight.review.ReportIndexedEntry
import dev.insight.review.ReportLink
import dev.insight.review.ReportProjectIndex
import dev.insight.review.ReportTargetKind
import dev.insight.review.ReportThemeColors
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryNode
import dev.insight.review.formatLinkLocation
import dev.insight.review.isMarkdownFileName
import dev.insight.review.linkTooltip
import dev.insight.review.looksLikeMarkdown
import dev.insight.review.parseReportLinkHref
import dev.insight.review.renderMarkdownReport
import dev.insight.review.renderPlainTextReport
import dev.insight.ui.onThemeChange
import dev.insight.ui.runOnEdtWithWriteIntent
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.StringReader
import javax.swing.AbstractAction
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
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.HyperlinkEvent
import javax.swing.text.html.HTMLDocument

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
    var onStatsChanged: () -> Unit = {}

    private val reportScope = lazy { uiCoroutineScope(project) }
    private val scope by reportScope
    private val textEdits = mutableMapOf<Boolean, ReportTextEdits>()
    private var disposed = false
    private var currentCard: JPanel? = null
    internal var navigation: ReportViewerNavigation? = null
        private set
    private var pendingFocusTarget: String? = null
    private var pendingFilterCaret: Int? = null
    private var latestContent: ReportViewerCard? = null
    private var snapshot: ProjectReportSnapshot? = null
    private var snapshotRevision: Int = -1
    private var snapshotDir: String? = null
    private var indexJob: Job? = null
    private var renderJob: Job? = null
    private var symbolNames: SymbolNames = SymbolNames.NONE
    private var symbolJob: Job? = null
    private var hoveredLink: ReportLink? = null
    private var reportFile: VirtualFile? = null

    /** Tile counts of a report released while its page is closed; cleared once a report renders or the source changes. */
    private var releasedStats: List<ReviewTileStat> = emptyList()
    private var reloadOnShow = false

    init {
        // Report HTML embeds theme colors as CSS, so re-render after a theme switch.
        onThemeChange(this) { rerenderForTheme() }
    }

    private fun rerenderForTheme() {
        if (disposed || view.rendered == null) return
        val text = view.rawContent
        if (text != null && view.rawContentSource === view.source) renderTextContent(text, latestContent)
    }

    /** Tile stats: empty before a report has been rendered; link and file counts once loaded. */
    val stats: List<ReviewTileStat>
        get() {
            val rendered = view.rendered ?: return releasedStats
            return listOf(
                countStat(rendered.links.size, "link"),
                countStat(rendered.referencedFiles.size, "file"),
            )
        }

    fun installNavigation(
        card: JPanel,
        page: JScrollPane,
        host: JComponent,
    ) {
        if (card === currentCard) navigation?.install(page, host)
    }

    fun update(content: ReportViewerCard?) {
        latestContent = content
        if (content == null) {
            navigation?.dispose()
            navigation = null
            pendingFocusTarget = null
            pendingFilterCaret = null
            currentCard = null
            hoveredLink = null
            releaseLoadedReport()
            return
        }
        if (snapshot != null && snapshotRevision != content.revision) {
            ensureProjectIndex(content, forceReload = true, rerender = view.source != null)
        }
    }

    /**
     * The page closed: drop the rendered HTML, the file text and the project index, which can be large, and keep only the
     * source, scroll and tile counts. [card] loads the report again when the page reopens. Pasted text stays, as it is the source.
     */
    private fun releaseLoadedReport() {
        if (view.rendered == null && !view.loading && snapshot == null && indexJob?.isActive != true) return
        renderJob?.cancel()
        indexJob?.cancel()
        val counts = stats
        view.rendered = null
        view.loading = false
        if (view.source !is ReportSource.PastedText) {
            view.rawContent = null
            view.rawContentSource = null
        }
        snapshot = null
        snapshotRevision = -1
        snapshotDir = null
        view.reportFiles = emptyList()
        view.indexLoaded = false
        if (view.source != null && view.errorMessage == null) {
            releasedStats = counts
            reloadOnShow = true
        }
    }

    fun card(content: ReportViewerCard): JPanel {
        latestContent = content
        captureFocusIfNeeded()
        val reload = reloadOnShow && view.source != null && view.rendered == null && !view.loading
        reloadOnShow = false
        if (snapshot == null || snapshotRevision != content.revision || snapshotDir != view.source?.reportFileDir) {
            ensureProjectIndex(content, forceReload = false, rerender = view.source != null && view.rendered == null)
        }
        // Pasted text re-renders once the index is ready; a file is read again. currentCard is not set yet, so no refresh runs here.
        if (reload && view.rawContent == null) loadAndRenderCurrent(content)

        val card =
            JPanel(BorderLayout()).apply {
                background = UIUtil.getListBackground()
                border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
            }
        val statusLabel =
            JLabel(defaultStatusText()).apply {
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
        textEdits.clear()
        val clean = relativePath.trim().replace('\\', '/').trimStart('/')
        val abs = snapshot?.index?.absolutePathFor(clean)
        view.source = ReportSource.ProjectFile(clean, abs)
        releasedStats = emptyList()
        view.rawTextOverride = null
        view.scroll = 0
        view.rendered = null
        view.rawContent = null
        view.rawContentSource = null
        view.errorMessage = null
        view.noticeMessage = null
        pendingFocusTarget = REPORT_VIEWER_PANE_NAME
        pendingFilterCaret = null
        loadAndRenderCurrent(latestContent)
    }

    /** Opens any IDE [VirtualFile] (inside or outside the project) in the report viewer. */
    fun openVirtualFile(file: VirtualFile) {
        textEdits.clear()
        val proj = project
        val indexedRel = snapshot?.index?.pathForAbsolute(file.path)
        val rel =
            indexedRel ?: if (proj != null) {
                readSynchronously {
                    val candidate = relativePath(proj, file.path)
                    if (candidate != file.path && findReportSourceFile(proj, candidate, file.path) != null) candidate else null
                }
            } else {
                null
            }
        view.source = if (rel != null) ReportSource.ProjectFile(rel, file.path) else ReportSource.ExternalFile(file)
        releasedStats = emptyList()
        view.rawTextOverride = null
        view.scroll = 0
        view.rendered = null
        view.rawContent = null
        view.rawContentSource = null
        view.errorMessage = null
        view.noticeMessage = null
        pendingFocusTarget = REPORT_VIEWER_PANE_NAME
        pendingFilterCaret = null
        loadAndRenderCurrent(latestContent)
    }

    /** Renders pasted report [text] directly against the current project index. */
    fun loadPastedText(
        text: String,
        label: String = "Pasted report",
    ) {
        textEdits.clear()
        val src = ReportSource.PastedText(label, text)
        view.source = src
        releasedStats = emptyList()
        view.rawTextOverride = null
        view.scroll = 0
        view.rendered = null
        view.errorMessage = null
        view.noticeMessage = null
        view.rawContent = text
        view.rawContentSource = src
        pendingFocusTarget = REPORT_VIEWER_PANE_NAME
        pendingFilterCaret = null
        renderTextContent(text, latestContent)
    }

    /** Reloads the project index and re-renders the active report. */
    fun reload() {
        textEdits.clear()
        val content = latestContent
        indexJob?.cancel()
        snapshot = null
        view.noticeMessage = null
        val src = view.source
        if (src != null) {
            pendingFocusTarget = REPORT_VIEWER_PANE_NAME
            pendingFilterCaret = null
            if (src !is ReportSource.PastedText) {
                view.rawContent = null
                view.rawContentSource = null
            }
            if (content != null) ensureProjectIndex(content, forceReload = true, rerender = false)
            loadAndRenderCurrent(content)
        } else {
            if (content != null) ensureProjectIndex(content, forceReload = true, rerender = false)
            refreshIfShowing()
        }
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
        val text = view.rawContent
        if (text != null && view.rawContentSource === view.source) {
            renderTextContent(text, latestContent)
        } else if (view.source != null) {
            loadAndRenderCurrent(latestContent)
        } else {
            refreshIfShowing()
        }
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

    /** The review-aware Context picker for the project file at relative [path], as a link to it would offer. */
    private fun filePick(path: String): () -> ContextPick? {
        val content = latestContent
        return captureReportLinkContextPick(
            project = project ?: return { null },
            kind = ReportTargetKind.FILE,
            path = path,
            lines = null,
            reviewFiles = content?.reviewFiles.orEmpty(),
            summaryTree = content?.summaryTree,
            reviewDestinations = reviewDestinations(),
            summaryActions = summaryActions,
            openOnWall = openOnWall,
            openOnCanvas = openOnCanvas,
            absolutePath = snapshot?.index?.absolutePathFor(path),
        )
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
            prepareContextPicker(proj, owner, RelativePoint(at.screenPoint), filePick(path))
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
                    openReportFile(proj, chosen.ref.path, null, absolutePath = snapshot?.index?.absolutePathFor(chosen.ref.path))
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
                    if (e.keyCode == KeyEvent.VK_ENTER) {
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
                            releasedStats = emptyList()
                            view.rendered = null
                            view.rawContent = null
                            view.rawContentSource = null
                            view.errorMessage = null
                            view.noticeMessage = null
                            pendingFocusTarget = REPORT_VIEWER_FILTER_NAME
                            pendingFilterCaret = null
                            onStatsChanged()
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

        val source = view.source
        val pane =
            JEditorPane().apply {
                name = REPORT_VIEWER_PANE_NAME
                editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
                isEditable = false
                isOpaque = true
                background = UIUtil.getListBackground()
                foreground = UIUtil.getLabelForeground()
                font = UIUtil.getLabelFont().forReportText()
                putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
                text = rendered.html
                caretPosition = 0
            }
        val mode = rendered.isPlainText
        val sourceText = view.rawContent
        val sourceFile = reportFile
        if (textEdits[mode]?.restore(pane.document) == false) textEdits.remove(mode)

        val originalDocument by lazy {
            (pane.editorKit.createDefaultDocument() as HTMLDocument).also {
                pane.editorKit.read(StringReader(rendered.html), it, 0)
            }
        }

        fun isCurrentReport() = !disposed && !view.loading && currentCard === card && view.source === source && view.rendered === rendered

        fun selectionSource(selection: ReportTextSelection): String? {
            val map = rendered.sourceMap ?: return null
            val edits = textEdits[mode]
            val document = if (edits == null) pane.document as HTMLDocument else originalDocument
            return reportSourceCopy(document, selection, map, mode, edits)
        }

        fun deleteSelection(selection: ReportTextSelection) {
            if (!isCurrentReport()) return
            val document = pane.document
            val length = selection.end - selection.start
            if (selection.end > document.length || document.getText(selection.start, length) != selection.text) return
            if (source !is ReportSource.PastedText) {
                fun notice(message: String) {
                    view.noticeMessage = InsightBundle.message(message)
                    statusLabel.foreground = UIUtil.getErrorForeground()
                    statusLabel.text = defaultStatusText()
                }

                val map = rendered.sourceMap ?: return
                val ranges = reportSourceDeletion(document as HTMLDocument, selection, map, mode)
                if (ranges.isEmpty()) {
                    notice("report.delete.noSource")
                    return
                }
                val proj = project ?: return

                // sourceText may be only the start of a long report; every deleted range lies within it.
                fun showsSourceOf(document: Document) = sourceText != null && document.immutableCharSequence.startsWith(sourceText)
                runOnEdtWithWriteIntent delete@{
                    val manager = FileDocumentManager.getInstance()
                    val file = sourceFile?.takeIf { it.isValid }
                    val fileDocument = file?.let(manager::getDocument)
                    if (file == null || fileDocument == null || !showsSourceOf(fileDocument)) {
                        notice("report.delete.sourceChanged")
                        return@delete
                    }
                    if (ReadonlyStatusHandler.getInstance(proj).ensureFilesWritable(listOf(file)).hasReadonlyFiles()) return@delete
                    if (!isCurrentReport()) return@delete
                    var edited = false
                    WriteCommandAction.runWriteCommandAction(
                        proj,
                        InsightBundle.message("context.action.report.delete"),
                        null,
                        Runnable {
                            if (file.isValid && fileDocument.isWritable && showsSourceOf(fileDocument)) {
                                for (range in ranges.asReversed()) fileDocument.deleteString(range.first, range.last + 1)
                                edited = true
                            }
                        },
                    )
                    if (!edited) {
                        notice("report.delete.sourceChanged")
                        return@delete
                    }
                    manager.saveDocument(fileDocument)
                    val updated = fileDocument.text.take(REPORT_READ_CHARS)
                    view.noticeMessage = null
                    view.rawContent = updated
                    pendingFocusTarget = REPORT_VIEWER_PANE_NAME
                    renderTextContent(updated, latestContent)
                }
                return
            }
            textEdits.getOrPut(mode) { ReportTextEdits(document) }.delete(document, selection)
            pane.caretPosition = selection.start
            hoveredLink = null
            pane.toolTipText = null
            statusLabel.text = defaultStatusText()
        }

        fun showSelectionContext(
            selection: ReportTextSelection,
            point: Point,
        ) {
            val proj = project ?: return
            val actions =
                ReportSelectionActions(
                    openChat = { excerpt ->
                        if (!disposed) openReportSelectionChat(proj, excerpt, this)
                    },
                    delete = { deleteSelection(selection) },
                )
            val links = reportLinksIn(pane.document, selection.start, selection.end, rendered.links)
            val index = snapshot?.index
            val destinations = reviewDestinations()
            prepareContextPicker(proj, pane, RelativePoint(pane, point)) {
                reportSelectionContextPick(
                    selection,
                    actions,
                    destinations,
                    links,
                    absolutePath = { index?.absolutePathFor(it) },
                    reviewFiles = content.reviewFiles,
                    openOnWall = openOnWall,
                )
            }
        }

        pane.addHyperlinkListener { event ->
            val linkId = parseReportLinkHref(event.description) ?: return@addHyperlinkListener
            val link = rendered.links.getOrNull(linkId) ?: return@addHyperlinkListener
            val mousePoint = (event.inputEvent as? MouseEvent)?.point
            when (event.eventType) {
                HyperlinkEvent.EventType.ENTERED -> {
                    hoveredLink = link
                    val tip = linkTooltipFor(link, content)
                    pane.toolTipText = tip
                    statusLabel.foreground = UIUtil.getContextHelpForeground()
                    statusLabel.text = tip
                }
                HyperlinkEvent.EventType.EXITED -> {
                    hoveredLink = null
                    pane.toolTipText = null
                    statusLabel.foreground =
                        if (view.noticeMessage != null) {
                            UIUtil.getErrorForeground()
                        } else {
                            UIUtil.getContextHelpForeground()
                        }
                    statusLabel.text = defaultStatusText()
                }
                HyperlinkEvent.EventType.ACTIVATED -> {
                    view.noticeMessage = null
                    val point = mousePoint ?: Point(pane.width / 2, pane.height / 2)
                    val shift = (event.inputEvent as? MouseEvent)?.isShiftDown == true
                    handleLinkActivation(link, pane, point, shift, content)
                }
            }
        }

        fun buildContextMenu(
            point: Point,
            link: ReportLink?,
        ): JPopupMenu? {
            val selection = ReportTextSelection.capture(pane)
            val menu = JPopupMenu()
            if (selection != null) {
                if (project != null) {
                    menu.add(
                        JMenuItem("Context…").apply {
                            name = "report-selection-action:Context"
                            addActionListener { showSelectionContext(selection, point) }
                        },
                    )
                }
                val sourceExcerpt = selectionSource(selection)
                menu.add(
                    JMenuItem(InsightBundle.message("context.action.report.copySource")).apply {
                        name = "report-selection-action:CopySource"
                        isEnabled = sourceExcerpt != null
                        addActionListener {
                            if (isCurrentReport() && sourceExcerpt != null) {
                                CopyPasteManager.getInstance().setContents(StringSelection(sourceExcerpt))
                            }
                        }
                    },
                )
                menu.add(
                    JMenuItem(InsightBundle.message("context.action.report.delete")).apply {
                        name = "report-selection-action:Delete"
                        addActionListener { deleteSelection(selection) }
                    },
                )
            }
            if (link != null && link.kind != ReportTargetKind.EXTERNAL_URL && project != null) {
                if (menu.componentCount > 0) menu.addSeparator()
                addLinkContextItems(menu, link, pane, point, content, hasSelection = selection != null)
            }
            return menu.takeIf { it.componentCount > 0 }
        }

        pane.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = maybeShowPopup(e)

                override fun mouseReleased(e: MouseEvent) = maybeShowPopup(e)

                private fun maybeShowPopup(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    val link = linkAtPoint(pane, e.point, rendered.links)
                    val menu = buildContextMenu(e.point, link) ?: return
                    menu.show(pane, e.x, e.y)
                    e.consume()
                }
            },
        )
        installContextKeys(
            pane,
            focusedBounds = {
                pane
                    .modelToView2D(pane.caretPosition.coerceIn(0, pane.document.length))
                    ?.let { Rectangle(it.x.toInt(), it.y.toInt(), 1, it.height.toInt().coerceAtLeast(16)) }
            },
            showMenu = { at ->
                val point = at.getPoint(pane)
                val link = hoveredLink ?: linkAtOffset(pane, pane.caretPosition, rendered.links)
                buildContextMenu(point, link)?.show(pane, point.x, point.y)
            },
            showPicker = { at ->
                val point = at.getPoint(pane)
                val selection = ReportTextSelection.capture(pane)
                if (selection != null) {
                    showSelectionContext(selection, point)
                } else {
                    val link = hoveredLink ?: linkAtOffset(pane, pane.caretPosition, rendered.links) ?: return@installContextKeys
                    triggerContextPicker(link, pane, point, content)
                }
            },
        )

        val contextKey = KeyStroke.getKeyStroke(KeyEvent.VK_K, InputEvent.ALT_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK)
        pane.getInputMap(JComponent.WHEN_FOCUSED).put(contextKey, "report-context-picker")
        pane.actionMap.put(
            "report-context-picker",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) {
                    val point =
                        pane
                            .modelToView2D(pane.caretPosition.coerceIn(0, pane.document.length))
                            ?.let { Point(it.x.toInt(), it.y.toInt() + it.height.toInt()) }
                            ?: Point(pane.width / 2, pane.height / 2)
                    val selection = ReportTextSelection.capture(pane)
                    if (selection != null) {
                        showSelectionContext(selection, point)
                    } else {
                        val link = hoveredLink ?: linkAtOffset(pane, pane.caretPosition, rendered.links) ?: return
                        triggerContextPicker(link, pane, point, content)
                    }
                }
            },
        )
        pane.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "report-delete-selection")
        pane.actionMap.put(
            "report-delete-selection",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) {
                    ReportTextSelection.capture(pane)?.let(::deleteSelection)
                }
            },
        )

        return JBScrollPane(pane).apply {
            name = REPORT_VIEWER_SCROLL_NAME
            border = null
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
            verticalScrollBar.unitIncrement = JBUI.scale(16)
            horizontalScrollBar.unitIncrement = JBUI.scale(16)
            // Keep toolbar and status bar pinned inside NoteCanvas.page(card).
            preferredSize = Dimension(JBUI.scale(760), JBUI.scale(520))
            val restore = view.scroll
            verticalScrollBar.addAdjustmentListener {
                if (currentCard === card) view.scroll = it.value
            }
            SwingUtilities.invokeLater {
                if (currentCard === card) {
                    verticalScrollBar.value = restore.coerceIn(0, maxOf(0, verticalScrollBar.maximum - verticalScrollBar.visibleAmount))
                }
            }
        }
    }

    private fun handleLinkActivation(
        link: ReportLink,
        owner: JEditorPane,
        point: Point,
        shiftDown: Boolean,
        content: ReportViewerCard,
    ) {
        if (link.kind == ReportTargetKind.EXTERNAL_URL) {
            link.externalUrl?.let(BrowserUtil::browse)
            return
        }
        val proj = project ?: return
        if (link.kind == ReportTargetKind.SYMBOL) {
            if (shiftDown) {
                triggerContextPicker(link, owner, point, content)
            } else {
                followSymbol(proj, link, owner, point) { openReportFile(proj, it.path, it.line..it.line, it.column, it.absolutePath) }
            }
            return
        }
        if (shiftDown || link.kind == ReportTargetKind.DIRECTORY) {
            triggerContextPicker(link, owner, point, content)
            return
        }
        if (link.isAmbiguous) {
            chooseCandidate(link, owner, point, "Open matching file…") { chosen ->
                openReportFile(proj, chosen, link.lines, link.column, absolutePath = snapshot?.index?.absolutePathFor(chosen))
            }
        } else {
            link.primaryPath?.let { path ->
                openReportFile(proj, path, link.lines, link.column, absolutePath = snapshot?.index?.absolutePathFor(path))
            }
        }
    }

    private fun addLinkContextItems(
        menu: JPopupMenu,
        link: ReportLink,
        owner: JEditorPane,
        point: Point,
        content: ReportViewerCard,
        hasSelection: Boolean,
    ) {
        val proj = project ?: return
        menu.add(
            JMenuItem(if (hasSelection) "Link context…" else "Context…").apply {
                name = "report-link-action:Context"
                addActionListener { triggerContextPicker(link, owner, point, content) }
            },
        )
        if (link.kind == ReportTargetKind.SYMBOL) {
            menu.add(
                JMenuItem("Go to declaration").apply {
                    name = "report-link-action:Declaration"
                    addActionListener {
                        followSymbol(
                            proj,
                            link,
                            owner,
                            point,
                        ) { openReportFile(proj, it.path, it.line..it.line, it.column, it.absolutePath) }
                    }
                },
            )
            menu.add(
                JMenuItem("Copy name").apply {
                    name = "report-link-action:CopyName"
                    addActionListener {
                        val text = link.symbol?.let { (it.qualifier + it.name).joinToString(".") } ?: link.displayText
                        CopyPasteManager.getInstance().setContents(StringSelection(text))
                    }
                },
            )
            return
        }
        if (link.kind == ReportTargetKind.FILE) {
            menu.add(
                JMenuItem("Open in editor").apply {
                    name = "report-link-action:Open"
                    addActionListener {
                        if (link.isAmbiguous) {
                            chooseCandidate(link, owner, point, "Open matching file…") { chosen ->
                                openReportFile(
                                    proj,
                                    chosen,
                                    link.lines,
                                    link.column,
                                    absolutePath = snapshot?.index?.absolutePathFor(chosen),
                                )
                            }
                        } else {
                            link.primaryPath?.let { path ->
                                openReportFile(proj, path, link.lines, link.column, absolutePath = snapshot?.index?.absolutePathFor(path))
                            }
                        }
                    }
                },
            )
            val primaryPath = link.primaryPath
            val primaryAbs = primaryPath?.let { snapshot?.index?.absolutePathFor(it) }?.let(ReportProjectIndex::normalizeAbsPath)
            val diffFile =
                if (vocabulary == ReviewVocabulary.DIFF && !link.isAmbiguous && primaryPath != null) {
                    val allDiffs = content.reviewFiles.filterIsInstance<ReviewFile>()
                    (
                        if (primaryAbs !=
                            null
                        ) {
                            allDiffs.firstOrNull { ReportProjectIndex.normalizeAbsPath(it.absolutePath) == primaryAbs }
                        } else {
                            null
                        }
                    )
                        ?: allDiffs.firstOrNull { it.path == primaryPath }
                } else {
                    null
                }
            if (diffFile != null) {
                menu.add(
                    JMenuItem("Open in IDE diff").apply {
                        name = "report-link-action:OpenDiff"
                        addActionListener { openReviewFileDiff(proj, diffFile, link.lines, content) }
                    },
                )
            }
        }
        menu.add(
            JMenuItem("Copy path").apply {
                name = "report-link-action:CopyPath"
                addActionListener {
                    val path = link.primaryPath ?: return@addActionListener
                    val text = if (link.kind == ReportTargetKind.FILE) formatLinkLocation(path, link.lines, link.column) else "$path/"
                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                }
            },
        )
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

    private fun triggerContextPicker(
        link: ReportLink,
        owner: JComponent,
        point: Point,
        content: ReportViewerCard,
    ) {
        val proj = project ?: return
        if (link.kind == ReportTargetKind.EXTERNAL_URL) return
        if (link.kind == ReportTargetKind.SYMBOL) {
            // A symbol's context is the file and line of the declaration it names.
            followSymbol(proj, link, owner, point) { declaration ->
                triggerContextPicker(
                    ReportLink(
                        link.id,
                        link.displayText,
                        ReportTargetKind.FILE,
                        listOf(declaration.path),
                        declaration.line..declaration.line,
                    ),
                    owner,
                    point,
                    content,
                )
            }
            return
        }

        fun showForPath(path: String) {
            val abs =
                when (link.kind) {
                    ReportTargetKind.FILE -> snapshot?.index?.absolutePathFor(path)
                    ReportTargetKind.DIRECTORY -> snapshot?.index?.absoluteDirPathFor(path)
                    ReportTargetKind.EXTERNAL_URL, ReportTargetKind.SYMBOL -> null
                }
            val prepare =
                captureReportLinkContextPick(
                    project = proj,
                    kind = link.kind,
                    path = path,
                    lines = link.lines,
                    reviewFiles = content.reviewFiles,
                    summaryTree = content.summaryTree,
                    reviewDestinations = reviewDestinations(),
                    summaryActions = summaryActions,
                    openOnWall = openOnWall,
                    openOnCanvas = openOnCanvas,
                    absolutePath = abs,
                )
            prepareContextPicker(proj, owner, RelativePoint(owner, point), prepare)
        }
        if (link.isAmbiguous) {
            val title = if (link.kind == ReportTargetKind.DIRECTORY) "Choose matching directory…" else "Choose matching file…"
            chooseCandidate(link, owner, point, title, ::showForPath)
        } else {
            link.primaryPath?.let(::showForPath)
        }
    }

    /** Looks up the declarations a symbol [link] names and passes the only one, or the one the reader picks, to [onChosen]. */
    private fun followSymbol(
        proj: Project,
        link: ReportLink,
        owner: JComponent,
        point: Point,
        onChosen: (SymbolCandidate) -> Unit,
    ) {
        val mention = link.symbol ?: return
        SymbolLinkNavigator.follow(
            project = proj,
            scope = scope,
            mention = mention,
            hints = link.symbolHints ?: SymbolHints(),
            at = { RelativePoint(owner, point) },
            notice = { message ->
                view.noticeMessage = message
                refreshIfShowing()
            },
            relativePath = { snapshot?.index?.pathForAbsolute(it.absolutePath) ?: it.path },
            open = onChosen,
        )
    }

    private fun chooseCandidate(
        link: ReportLink,
        owner: JComponent,
        point: Point,
        title: String,
        onChosen: (String) -> Unit,
    ) {
        JBPopupFactory
            .getInstance()
            .createPopupChooserBuilder(link.candidates)
            .setTitle(title)
            .setItemChosenCallback(onChosen)
            .createPopup()
            .show(RelativePoint(owner, point))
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

    private fun ensureProjectIndex(
        content: ReportViewerCard,
        forceReload: Boolean,
        rerender: Boolean,
    ) {
        if (disposed) return
        val proj = project
        val reportDir = view.source?.reportFileDir
        if (proj == null || proj.isDisposed) {
            val entries =
                content.reviewFiles.map {
                    ReportIndexedEntry(it.path, it.absolutePath.takeIf { abs -> abs.isNotBlank() }, inReviewScope = true)
                }
            snapshot = ProjectReportSnapshot(ReportProjectIndex(fileEntries = entries, reportFileDir = reportDir), emptyList())
            snapshotRevision = content.revision
            snapshotDir = reportDir
            view.indexLoaded = true
            val currentSource = view.source
            val currentText = view.rawContent
            if (rerender &&
                currentSource != null &&
                currentText != null &&
                view.rawContentSource === currentSource &&
                renderJob?.isActive != true
            ) {
                renderTextContent(currentText, content)
            }
            return
        }
        loadSymbolNames(proj)
        if (!forceReload && indexJob?.isActive == true && snapshotRevision == content.revision && snapshotDir == reportDir) return
        indexJob?.cancel()
        val reviewFilesSnapshot = content.reviewFiles
        val revision = content.revision
        indexJob =
            scope.launch {
                try {
                    val loaded = proj.service<ProjectReportFiles>().snapshotFor(reviewFilesSnapshot, reportDir, fresh = forceReload)
                    if (disposed || proj.isDisposed) return@launch
                    snapshot = loaded
                    snapshotRevision = revision
                    snapshotDir = reportDir
                    view.reportFiles = loaded.reportFiles
                    view.indexLoaded = true
                    val currentSource = view.source
                    val currentText = view.rawContent
                    val canRerender =
                        currentSource != null &&
                            currentText != null &&
                            view.rawContentSource === currentSource &&
                            renderJob?.isActive != true
                    if ((rerender || currentSource != null) && canRerender) {
                        renderTextContent(currentText!!, latestContent ?: content)
                    } else {
                        refreshIfShowing()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is ControlFlowException) throw e
                    LOG.warn("Could not index project report files", e)
                }
            }
    }

    /** Loads the project's declared names, which wait for indexing, and renders the report again once they link symbols. */
    private fun loadSymbolNames(proj: Project) {
        if (symbolJob?.isActive == true) return
        symbolJob =
            scope.launch {
                try {
                    val names = ProjectSymbols.names(proj)
                    if (disposed || proj.isDisposed || names === symbolNames) return@launch
                    symbolNames = names
                    val currentSource = view.source
                    val currentText = view.rawContent
                    if (currentSource != null &&
                        currentText != null &&
                        view.rawContentSource === currentSource &&
                        renderJob?.isActive != true
                    ) {
                        renderTextContent(currentText, latestContent)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is ControlFlowException) throw e
                    LOG.warn("Could not collect project symbol names", e)
                }
            }
    }

    private fun loadAndRenderCurrent(content: ReportViewerCard?) {
        if (disposed) return
        val src = view.source ?: return
        renderJob?.cancel()
        view.loading = true
        view.errorMessage = null
        refreshIfShowing()

        renderJob =
            scope.launch {
                try {
                    val (file, text) =
                        when (src) {
                            is ReportSource.PastedText -> null to src.text
                            is ReportSource.ExternalFile -> {
                                src.file to
                                    (readVirtualFileTextSuspending(src.file, REPORT_READ_CHARS) ?: error("Cannot read ${src.label}"))
                            }
                            is ReportSource.ProjectFile -> {
                                val proj = project ?: error("No active project")
                                val abs = src.absolutePath ?: snapshot?.index?.absolutePathFor(src.path)
                                val file =
                                    findReportSourceFileSuspending(proj, src.path, abs)
                                        ?: error("Cannot find ${src.path} in the project")
                                file to (readVirtualFileTextSuspending(file, REPORT_READ_CHARS) ?: error("Cannot read ${src.path}"))
                            }
                        }
                    if (disposed || view.source !== src) return@launch
                    reportFile = file
                    view.rawContent = text
                    view.rawContentSource = src
                    renderLoadedText(src, text, latestContent ?: content)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is ControlFlowException) throw e
                    LOG.warn("Could not load report", e)
                    if (!disposed && view.source === src) {
                        view.loading = false
                        view.rendered = null
                        view.rawContent = null
                        view.rawContentSource = null
                        view.errorMessage = e.message ?: "Could not load report"
                        releasedStats = emptyList()
                        pendingFocusTarget = null
                        pendingFilterCaret = null
                        onStatsChanged()
                        refreshIfShowing()
                    }
                }
            }
    }

    private fun renderTextContent(
        text: String,
        content: ReportViewerCard?,
    ) {
        if (disposed) return
        val src = view.source ?: return
        renderJob?.cancel()
        view.loading = true
        renderJob =
            scope.launch {
                try {
                    renderLoadedText(src, text, content)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is ControlFlowException) throw e
                    LOG.warn("Could not render report", e)
                }
            }
    }

    private suspend fun renderLoadedText(
        src: ReportSource,
        text: String,
        content: ReportViewerCard?,
    ) {
        for (attempt in 0 until 2) {
            val effectiveContent = latestContent ?: content
            val index = ensureIndexReady(effectiveContent, src.reportFileDir)
            val usedSnapshot = snapshot
            val usedSymbols = symbolNames
            if (disposed || view.source !== src) return
            val rawMode = isRawMode()
            val colors = reportThemeColors()
            val rendered =
                withContext(Dispatchers.Default) {
                    if (rawMode) {
                        renderPlainTextReport(text, index, colors, mapSource = true, symbols = usedSymbols)
                    } else {
                        renderMarkdownReport(text, index, colors, mapSource = true, symbols = usedSymbols)
                    }
                }
            if (disposed || view.source !== src) return
            val latestSnapshot = snapshot
            if (attempt == 0 && latestSnapshot != null && latestSnapshot !== usedSnapshot && snapshotDir == src.reportFileDir) {
                continue
            }
            if (attempt == 0 && symbolNames !== usedSymbols) continue
            view.rendered = rendered
            releasedStats = emptyList()
            view.loading = false
            view.errorMessage = null
            onStatsChanged()
            refreshIfShowing()
            return
        }
    }

    private suspend fun ensureIndexReady(
        content: ReportViewerCard?,
        reportFileDir: String?,
    ): ReportProjectIndex {
        val proj = project
        val reviewFiles = content?.reviewFiles.orEmpty()
        val rev = content?.revision ?: -1
        val existing = snapshot
        if (existing != null && snapshotRevision == rev && snapshotDir == reportFileDir) {
            return existing.index
        }
        if (proj == null || proj.isDisposed) {
            val entries =
                reviewFiles.map {
                    ReportIndexedEntry(it.path, it.absolutePath.takeIf { abs -> abs.isNotBlank() }, inReviewScope = true)
                }
            return ReportProjectIndex(fileEntries = entries, reportFileDir = reportFileDir)
        }
        val loaded = proj.service<ProjectReportFiles>().snapshotFor(reviewFiles, reportFileDir)
        if (!disposed) {
            snapshot = loaded
            snapshotRevision = rev
            snapshotDir = reportFileDir
            view.reportFiles = loaded.reportFiles
            view.indexLoaded = true
        }
        return loaded.index
    }

    private fun linkTooltipFor(
        link: ReportLink,
        content: ReportViewerCard,
    ): String {
        val path = link.primaryPath
        val inScope = isLinkInReviewScope(path, snapshot?.index?.reviewScopeFiles, content.reviewFiles.map { it.path })
        return linkTooltip(link, inScope, vocabulary == ReviewVocabulary.DIFF)
    }

    private fun defaultStatusText(): String =
        reportStatusText(view.noticeMessage, view.rendered, view.source != null, view.loading, view.reportFiles.size)

    private fun linkAtPoint(
        pane: JEditorPane,
        point: Point,
        links: List<ReportLink>,
    ): ReportLink? {
        val pos = pane.viewToModel2D(point)
        return if (pos >= 0) linkAtOffset(pane, pos, links) else null
    }

    private fun linkAtOffset(
        pane: JEditorPane,
        offset: Int,
        links: List<ReportLink>,
    ): ReportLink? = reportLinkAtOffset(pane.document, offset, links)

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
        symbolJob?.cancel()
        indexJob?.cancel()
        renderJob?.cancel()
        if (reportScope.isInitialized()) scope.cancel()
        navigation?.dispose()
        navigation = null
        currentCard = null
        latestContent = null
    }

    private companion object {
        const val SELECT_REPORT_ITEM = "Select project report…"
    }
}

/** The current IDE theme's colors for rendered report text. */
internal fun reportThemeColors(): ReportThemeColors {
    val bg = UIUtil.getListBackground()
    val fg = UIUtil.getLabelForeground()
    val muted = UIUtil.getContextHelpForeground()
    val border = JBColor.border()
    val linkFg = JBUI.CurrentTheme.Link.Foreground.ENABLED
    val codeBg = JBColor(Color(0xF2F4F7), Color(0x2B2D30))
    val codeBlockBg = JBColor(Color(0xF6F8FA), Color(0x26282E))
    val linkBg = JBColor(Color(0xEEF4FF), Color(0x263449))
    val ambigBg = JBColor(Color(0xFFF4E5), Color(0x453520))
    val tableHeaderBg = JBColor(Color(0xF5F7FA), Color(0x32343A))
    return ReportThemeColors(
        text = "#${ColorUtil.toHex(fg)}",
        muted = "#${ColorUtil.toHex(muted)}",
        background = "#${ColorUtil.toHex(bg)}",
        codeBg = "#${ColorUtil.toHex(codeBg)}",
        codeBlockBg = "#${ColorUtil.toHex(codeBlockBg)}",
        border = "#${ColorUtil.toHex(border)}",
        linkFg = "#${ColorUtil.toHex(linkFg)}",
        linkBg = "#${ColorUtil.toHex(linkBg)}",
        ambiguousLinkBg = "#${ColorUtil.toHex(ambigBg)}",
        tableHeaderBg = "#${ColorUtil.toHex(tableHeaderBg)}",
    )
}

/**
 * How many characters of a report file are read: enough that the text is still over [MAX_REPORT_CHARS] after CRLF line
 * endings become LF, so the rendered report shows its truncation notice, without loading a huge log whole.
 */
private const val REPORT_READ_CHARS = MAX_REPORT_CHARS * 2 + 1
