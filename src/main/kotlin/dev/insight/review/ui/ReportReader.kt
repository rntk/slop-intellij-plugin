package dev.insight.review.ui

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.context.ReportSelectionActions
import dev.insight.context.prepareContextPicker
import dev.insight.linkedtext.RenderedReport
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.ReportTextSelection
import dev.insight.linkedtext.parseReportLinkHref
import dev.insight.linkedtext.reportLinkAtOffset
import dev.insight.linkedtext.reportLinksIn
import dev.insight.ui.installContextKeys
import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.StringReader
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.HyperlinkEvent
import javax.swing.text.html.HTMLDocument

/**
 * Shows a rendered report with its links, menus and keys, and deletes selected text: from the report's file, or only from what
 * is shown for pasted text. It keeps the display-only deletions and the hovered link while the page is rebuilt.
 */
internal class ReportReader(
    private val project: Project?,
    private val view: ReportViewerState,
    private val loader: ReportLoader,
    private val links: ReportLinkActions,
    private val host: AtomsContextHost,
    private val openChat: (Project, String) -> Unit,
    /** Focuses the report once its file was edited and it is rendered again. */
    private val focusReloaded: () -> Unit,
) {
    /** Display-only deletions by raw-text mode. */
    private val textEdits = mutableMapOf<Boolean, ReportTextEdits>()
    private var hoveredLink: ReportLink? = null

    /** Another report is opened, or this one is read again: what was deleted from the display returns. */
    fun forgetEdits() = textEdits.clear()

    fun forgetHover() {
        hoveredLink = null
    }

    /** The view of [rendered]; [shown] tells whether the page it is on is still the current one. */
    fun open(
        rendered: RenderedReport,
        content: ReportViewerCard,
        statusLabel: JLabel,
        shown: () -> Boolean,
    ): JComponent = Page(rendered, content, statusLabel, shown).build()

    private inner class Page(
        private val rendered: RenderedReport,
        private val content: ReportViewerCard,
        private val statusLabel: JLabel,
        private val shown: () -> Boolean,
    ) {
        private val source = view.source
        private val pane =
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
        private val mode = rendered.isPlainText
        private val sourceText = view.rawContent
        private val sourceFile = loader.file

        init {
            if (textEdits[mode]?.restore(pane.document) == false) textEdits.remove(mode)
        }

        private val originalDocument by lazy {
            (pane.editorKit.createDefaultDocument() as HTMLDocument).also {
                pane.editorKit.read(StringReader(rendered.html), it, 0)
            }
        }

        private fun isCurrentReport() = !view.loading && shown() && view.source === source && view.rendered === rendered

        private fun selectionSource(selection: ReportTextSelection): String? {
            val map = rendered.sourceMap ?: return null
            val edits = textEdits[mode]
            val document = if (edits == null) pane.document as HTMLDocument else originalDocument
            return reportSourceCopy(document, selection, map, mode, edits)
        }

        private fun deleteSelection(selection: ReportTextSelection) {
            if (!isCurrentReport()) return
            val document = pane.document
            val length = selection.end - selection.start
            if (selection.end > document.length || document.getText(selection.start, length) != selection.text) return
            if (source !is ReportSource.PastedText) {
                fun notice(message: String) {
                    view.noticeMessage = InsightBundle.message(message)
                    statusLabel.foreground = UIUtil.getErrorForeground()
                    statusLabel.text = view.statusText()
                }

                val map = rendered.sourceMap ?: return
                val ranges = reportSourceDeletion(document as HTMLDocument, selection, map, mode)
                if (ranges.isEmpty()) {
                    notice("report.delete.noSource")
                    return
                }
                val proj = project ?: return

                when (val result = deleteFromReportFile(proj, sourceFile, sourceText, ranges, ::isCurrentReport)) {
                    is ReportDeletionResult.Deleted -> {
                        val updated = result.document.text.take(REPORT_READ_CHARS)
                        view.noticeMessage = null
                        view.rawContent = updated
                        focusReloaded()
                        loader.show(updated)
                    }
                    ReportDeletionResult.SourceChanged -> notice("report.delete.sourceChanged")
                    ReportDeletionResult.Abandoned -> Unit
                }
                return
            }
            textEdits.getOrPut(mode) { ReportTextEdits(document) }.delete(document, selection)
            pane.caretPosition = selection.start
            hoveredLink = null
            pane.toolTipText = null
            statusLabel.text = view.statusText()
        }

        private fun showSelectionContext(
            selection: ReportTextSelection,
            point: Point,
        ) {
            val proj = project ?: return
            val actions =
                ReportSelectionActions(
                    openChat = { excerpt -> openChat(proj, excerpt) },
                    delete = { deleteSelection(selection) },
                )
            val links = reportLinksIn(pane.document, selection.start, selection.end, rendered.links)
            val index = loader.index
            val destinations = host.reviewDestinations()
            prepareContextPicker(proj, pane, RelativePoint(pane, point)) {
                reportSelectionContextPick(
                    selection,
                    actions,
                    destinations,
                    links,
                    absolutePath = { index?.absolutePathFor(it) },
                    reviewFiles = content.reviewFiles,
                    openOnWall = host.openOnWall,
                )
            }
        }

        private fun buildContextMenu(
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
                links.addContextItems(menu, link, pane, point, content, hasSelection = selection != null)
            }
            return menu.takeIf { it.componentCount > 0 }
        }

        /** Wires the pane's links, menus and keys, and returns it in its scroll pane. */
        fun build(): JComponent {
            pane.addHyperlinkListener { event ->
                val linkId = parseReportLinkHref(event.description) ?: return@addHyperlinkListener
                val link = rendered.links.getOrNull(linkId) ?: return@addHyperlinkListener
                val mousePoint = (event.inputEvent as? MouseEvent)?.point
                when (event.eventType) {
                    HyperlinkEvent.EventType.ENTERED -> {
                        hoveredLink = link
                        val tip = links.tooltip(link, content)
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
                        statusLabel.text = view.statusText()
                    }
                    HyperlinkEvent.EventType.ACTIVATED -> {
                        view.noticeMessage = null
                        val point = mousePoint ?: Point(pane.width / 2, pane.height / 2)
                        val shift = (event.inputEvent as? MouseEvent)?.isShiftDown == true
                        links.activate(link, pane, point, shift, content)
                    }
                }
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
                        links.showContextPicker(link, pane, point, content)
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
                            links.showContextPicker(link, pane, point, content)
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
                    if (shown()) view.scroll = it.value
                }
                SwingUtilities.invokeLater {
                    if (shown()) {
                        verticalScrollBar.value = restore.coerceIn(0, maxOf(0, verticalScrollBar.maximum - verticalScrollBar.visibleAmount))
                    }
                }
            }
        }
    }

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
}
