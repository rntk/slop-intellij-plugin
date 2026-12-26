package dev.insight.review.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import dev.insight.context.ContextPick
import dev.insight.context.prepareContextPicker
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportProjectIndex
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.copiedLinkPath
import dev.insight.linkedtext.copiedSymbolName
import dev.insight.linkedtext.linkTooltip
import dev.insight.linkedtext.openReportFile
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolHints
import dev.insight.links.SymbolLinkNavigator
import dev.insight.model.ReviewFile
import dev.insight.review.ReviewVocabulary
import kotlinx.coroutines.CoroutineScope
import java.awt.Point
import java.awt.datatransfer.StringSelection
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

/**
 * What a report's links do: open their file, declaration or URL, offer a Context picker and menu items, and describe
 * themselves. [index] resolves their paths at the time of the action, as the project may be indexed again under a shown report.
 */
internal class ReportLinkActions(
    private val project: Project?,
    private val vocabulary: ReviewVocabulary,
    private val host: AtomsContextHost,
    private val scope: () -> CoroutineScope,
    private val index: () -> ReportProjectIndex?,
    /** Shows why a link could not be followed. */
    private val notice: (String) -> Unit,
    /** Opens the review's diff of a file, at lines when given. */
    private val openDiff: (Project, ReviewFile, IntRange?, ReportViewerCard) -> Unit,
) {
    fun activate(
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
                showContextPicker(link, owner, point, content)
            } else {
                followSymbol(proj, link, owner, point) { openReportFile(proj, it.path, it.line..it.line, it.column, it.absolutePath) }
            }
            return
        }
        if (shiftDown || link.kind == ReportTargetKind.DIRECTORY) {
            showContextPicker(link, owner, point, content)
            return
        }
        openFile(proj, link, owner, point)
    }

    /** Opens the file a [link] names, letting the reader choose when it matches several. */
    private fun openFile(
        proj: Project,
        link: ReportLink,
        owner: JComponent,
        point: Point,
    ) {
        if (link.isAmbiguous) {
            chooseCandidate(link, owner, point, "Open matching file…") { chosen ->
                openReportFile(proj, chosen, link.lines, link.column, absolutePath = index()?.absolutePathFor(chosen))
            }
        } else {
            link.primaryPath?.let { path ->
                openReportFile(proj, path, link.lines, link.column, absolutePath = index()?.absolutePathFor(path))
            }
        }
    }

    fun addContextItems(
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
                addActionListener { showContextPicker(link, owner, point, content) }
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
                        CopyPasteManager.getInstance().setContents(StringSelection(copiedSymbolName(link)))
                    }
                },
            )
            return
        }
        if (link.kind == ReportTargetKind.FILE) {
            menu.add(
                JMenuItem("Open in editor").apply {
                    name = "report-link-action:Open"
                    addActionListener { openFile(proj, link, owner, point) }
                },
            )
            val primaryPath = link.primaryPath
            val primaryAbs = primaryPath?.let { index()?.absolutePathFor(it) }?.let(ReportProjectIndex::normalizeAbsPath)
            val diffFile =
                if (vocabulary == ReviewVocabulary.DIFF && !link.isAmbiguous && primaryPath != null) {
                    linkedDiffFile(content.reviewFiles.filterIsInstance<ReviewFile>(), primaryPath, primaryAbs)
                } else {
                    null
                }
            if (diffFile != null) {
                menu.add(
                    JMenuItem("Open in IDE diff").apply {
                        name = "report-link-action:OpenDiff"
                        addActionListener { openDiff(proj, diffFile, link.lines, content) }
                    },
                )
            }
        }
        menu.add(
            JMenuItem("Copy path").apply {
                name = "report-link-action:CopyPath"
                addActionListener {
                    val text = copiedLinkPath(link) ?: return@addActionListener
                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                }
            },
        )
    }

    fun showContextPicker(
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
                showContextPicker(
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
                    ReportTargetKind.FILE -> index()?.absolutePathFor(path)
                    ReportTargetKind.DIRECTORY -> index()?.absoluteDirPathFor(path)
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
                    reviewDestinations = host.reviewDestinations(),
                    summaryActions = host.summaryActions,
                    openOnWall = host.openOnWall,
                    openOnCanvas = host.openOnCanvas,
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
            scope = scope(),
            mention = mention,
            hints = link.symbolHints ?: SymbolHints(),
            at = { RelativePoint(owner, point) },
            notice = notice,
            relativePath = { index()?.pathForAbsolute(it.absolutePath) ?: it.path },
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

    /** The review-aware Context picker for the project file at relative [path], as a link to it would offer. */
    fun filePick(
        path: String,
        content: ReportViewerCard?,
    ): () -> ContextPick? {
        return captureReportLinkContextPick(
            project = project ?: return { null },
            kind = ReportTargetKind.FILE,
            path = path,
            lines = null,
            reviewFiles = content?.reviewFiles.orEmpty(),
            summaryTree = content?.summaryTree,
            reviewDestinations = host.reviewDestinations(),
            summaryActions = host.summaryActions,
            openOnWall = host.openOnWall,
            openOnCanvas = host.openOnCanvas,
            absolutePath = index()?.absolutePathFor(path),
        )
    }

    fun tooltip(
        link: ReportLink,
        content: ReportViewerCard,
    ): String {
        val path = link.primaryPath
        val inScope = isLinkInReviewScope(path, index()?.reviewScopeFiles, content.reviewFiles.map { it.path })
        return linkTooltip(link, inScope, vocabulary == ReviewVocabulary.DIFF)
    }
}

/** The review's diff of a linked file: the one at [absolutePath] (normalized) when there is one, else the one at [path]. */
internal fun linkedDiffFile(
    diffs: List<ReviewFile>,
    path: String,
    absolutePath: String?,
): ReviewFile? =
    absolutePath?.let { abs -> diffs.firstOrNull { ReportProjectIndex.normalizeAbsPath(it.absolutePath) == abs } }
        ?: diffs.firstOrNull { it.path == path }
