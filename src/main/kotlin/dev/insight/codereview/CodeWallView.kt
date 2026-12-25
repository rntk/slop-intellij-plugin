package dev.insight.codereview

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.awt.RelativePoint
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.capturedSourcePick
import dev.insight.context.prepareContextPicker
import dev.insight.linkedtext.openReportFile
import dev.insight.model.CodeFile
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewVocabulary
import dev.insight.review.WallBlock
import dev.insight.review.WallChatText
import dev.insight.review.WallLine
import dev.insight.review.wall.AddedWallSource
import dev.insight.review.wall.WALL_LOAD_CHUNK
import dev.insight.review.wall.WALL_MENU_KEY
import dev.insight.review.wall.WallCardStore
import dev.insight.review.wall.WallChats
import dev.insight.review.wall.WallHighlighter
import dev.insight.review.wall.WallLabels
import dev.insight.review.wall.WallLinkSupport
import dev.insight.review.wall.WallSyntax
import dev.insight.review.wall.WallView
import dev.insight.review.wall.wallRowSpans
import dev.insight.review.wall.wallSideExtents
import kotlinx.coroutines.CoroutineScope
import javax.swing.JPanel

/**
 * The Code wall page: the shared [WallView] showing one numbered source block per file in scope. Blocks are built once per
 * snapshot of the wall's files, so a rebuild that only brings summaries keeps them.
 */
internal class CodeWallView(
    /** Opens the file at the path in the editor, at the double-clicked line when there is one. */
    private val openFile: (path: String, line: Int?) -> Unit,
    /** Shown as a link when the wall holds a subset of the scope. */
    showAllFiles: () -> Unit,
    /** Each file's chats, opened from the Chat tab on its block's right edge; without them blocks have no tab. */
    chats: WallChats? = null,
    /** The project the files' syntax highlighting is looked up for; highlighting still works without one for most file types. */
    private val project: Project? = null,
    /** Destinations belonging to the review that owns this wall. */
    private val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    private val summaryActions: ContextSummaryActions? = null,
    scope: CoroutineScope? = null,
    private val allFiles: (() -> List<CodeFile>)? = null,
    private val summaryTree: (() -> ReviewSummaryTree?)? = null,
    private val openOnWall: ((List<CodeFile>, String) -> Unit)? = null,
    /** Number of source blocks loaded per chunk so large scopes stay responsive. */
    loadChunk: Int = WALL_LOAD_CHUNK,
) : Disposable {
    private val store: WallCardStore<CodeFile> =
        WallCardStore(
            isDiffWall = false,
            addedSourceBadge = "outside scope",
            buildBlock = ::codeWallBlock,
            expandScopeBlock = ::codeWallExpandBlock,
            allFiles = allFiles,
            project = project,
            summaryTree = summaryTree,
            reviewDestinations = reviewDestinations,
            summaryActions = summaryActions,
            openOnWall = openOnWall?.let { open -> { srcs, title -> open(srcs.filterIsInstance<CodeFile>(), title) } },
            openOnCanvas = null,
            currentDisplayedBlock = { path -> view.blocks.firstOrNull { it.block.path == path }?.block },
            onChanged = { view.show(it) },
        )

    val view: WallView =
        WallView(
            CODE_WALL_LABELS,
            openLine = ::openWallTarget,
            showAll = showAllFiles,
            chats = chats,
            highlighter = codeWallHighlighter(project, store::scopeFileFor, store::addedSourceFor),
            openOnCanvas = null,
            onContext = project?.let { p -> { block, line, point -> showContext(p, block, line, point) } },
            summarize = summaryActions?.let { actions -> { path -> actions.generate(path, SummaryKind.FILE) } },
            cardWidthScale = 1.0,
            links =
                WallLinkSupport(
                    project = project,
                    coroutineScope = scope,
                    linkHost = store,
                    canSummarize =
                        summaryActions?.let { actions ->
                            { path -> !store.isAddedSource(path) && actions.available(path, SummaryKind.FILE) }
                        },
                    onRemoveBlock = store::removeAdded,
                ),
            loadChunk = loadChunk,
        ).also { Disposer.register(this, it) }
    val card: JPanel get() = view.card

    private fun openWallTarget(
        path: String,
        line: WallLine?,
    ) {
        if (store.scopeFileFor(path) != null) {
            openFile(path, line?.new)
            return
        }
        val added = store.addedSourceFor(path) ?: return
        val p = project
        if (p != null) {
            openReportFile(p, added.path, line?.new?.let { it..it }, absolutePath = added.absolutePath)
        } else {
            openFile(path, line?.new)
        }
    }

    /** Opens the context picker for a right-click on [block]: the source scopes at the row, or only the file for the header. */
    private fun showContext(
        project: Project,
        block: WallBlock,
        line: WallLine?,
        point: RelativePoint,
    ) {
        val file = store.scopeFileFor(block.path)
        val path = file?.path ?: store.addedSourceFor(block.path)?.path ?: return
        val abs = file?.absolutePath ?: store.addedSourceFor(block.path)?.absolutePath
        val text = file?.text ?: store.addedSourceFor(block.path)?.text ?: return
        val data = ContextData().put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations())
        if (file != null) summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        val lineNumber = line?.new
        prepareContextPicker(project, point.component, point) {
            capturedSourcePick(project, ContextOrigin.CODE_WALL, path, abs, text, lineNumber, data)
        }
    }

    /** Shows [content]; a new scope relays the blocks out, the same scope keeps where they were moved. */
    fun show(content: CodeWallContent) = store.show(content.scope, content.files, content.summaries)

    override fun dispose() = Unit
}

/** Colours a source block from its file's whole text, lexed only as far as the block shows. */
internal fun codeWallHighlighter(
    project: Project?,
    file: (path: String) -> CodeFile?,
): WallHighlighter = codeWallHighlighter(project, file) { null }

internal fun codeWallHighlighter(
    project: Project?,
    file: (path: String) -> CodeFile?,
    source: (path: String) -> AddedWallSource?,
) = WallHighlighter { block ->
    val code = file(block.path)
    val path = code?.path ?: source(block.path)?.path ?: return@WallHighlighter null
    val text = code?.text ?: source(block.path)?.text ?: return@WallHighlighter null
    val last = wallSideExtents(block.lines).second
    if (last == 0) return@WallHighlighter null
    return@WallHighlighter {
        WallSyntax.side(project, path, text, last)?.let { wallRowSpans(block.lines, null, it) }
    }
}

/** The words and component names of the Code wall. */
internal val CODE_WALL_LABELS =
    WallLabels(
        id = "code-wall",
        header = { title, count -> "${ReviewVocabulary.CODE.wallName} · $title · $count file${if (count == 1) "" else "s"}" },
        controls =
            """<html>Drag a block to move it; drag the empty canvas, or middle-drag anywhere, to pan<br>
        |Double-click a line, or press Enter on the active block, to open the file in the editor at that line<br>
        |${WALL_MENU_KEY}wheel or $WALL_MENU_KEY= / $WALL_MENU_KEY− zooms, ${WALL_MENU_KEY}0 resets to 100%, F or ${WALL_MENU_KEY}Shift+0 fits the whole wall<br>
        |Arrows, Page Up/Down, Space / Shift+Space and Home/End scroll; Shift scrolls sideways<br>
        |Click a block to focus and zoom in. Tab / Shift+Tab step through blocks<br>
        |The wheel and scroll keys use the focused block where it can scroll and the canvas on other axes<br>
        |Esc restores canvas navigation. Press Esc again to clear the current block<br>
        |Skim above the wall, or M, reads every file whole in one column<br>
        |Compact in a block's header, or C, caps a tall block; its source scrolls inside<br>
        |Summary in a block's header shows the file's summary above its source<br>
        |Chat on a block's right edge unfolds a chat about that file; Esc in it folds it again<br>
        |Chat about these files, above the wall, opens a chat about every file it shows</html>
            """.trimMargin(),
        showAll = "Show all files",
        canvasChatLink = "Chat about these files",
        canvasChatLinkTooltip = "Chat about every file on the wall",
        emptyWall = "No source files in this scope",
        emptyBlock = "Empty file",
        hiddenLines = { count -> "⋯ $count more lines; double-click to open the file" },
        expandTooltip = "Show the whole file (C)",
        compactTooltip = "Cap the block's height; its source scrolls inside (C)",
        bodyTooltip = "Hide this file's summary",
        summaryTooltip = "Show this file's summary above its source",
        chatTabTooltip = "Chat about this file",
        fileChat = { path ->
            WallChatText(
                title = "Chat · ${path.substringAfterLast('/')}",
                titleTooltip = "Ask about $path; the rest of the scope and project files are read when needed",
                placeholder = "Ask about this file… (Enter sends)",
                historyTooltip = "Earlier chats about this file",
                newChatTooltip = "Start an independent chat about this file; earlier chats stay in the list",
            )
        },
        canvasChat =
            WallChatText(
                title = "Chat · all files on the wall",
                titleTooltip = "Ask about every file on the wall; the rest of the scope and project files are read when needed",
                placeholder = "Ask about these files… (Enter sends)",
                historyTooltip = "Earlier chats about the wall's files",
                newChatTooltip = "Start an independent chat about the wall's files; earlier chats stay in the list",
            ),
    )
