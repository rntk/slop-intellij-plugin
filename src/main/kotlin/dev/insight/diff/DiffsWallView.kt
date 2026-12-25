package dev.insight.diff

import com.intellij.diff.DiffManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.awt.RelativePoint
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextSummaryActions
import dev.insight.context.REVIEW_CONTEXT_FILES
import dev.insight.context.capturedSourcePick
import dev.insight.context.changeScope
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.linkedtext.openReportFile
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.EvidenceLine
import dev.insight.review.LineSide
import dev.insight.review.LineTrace
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewVocabulary
import dev.insight.review.WallBlock
import dev.insight.review.WallChatText
import dev.insight.review.WallLine
import dev.insight.review.wall.AddedWallSource
import dev.insight.review.wall.WALL_LOAD_CHUNK
import dev.insight.review.wall.WALL_MENU_KEY
import dev.insight.review.wall.WALL_SKIM_CONTROLS
import dev.insight.review.wall.WallCardStore
import dev.insight.review.wall.WallChats
import dev.insight.review.wall.WallHighlighter
import dev.insight.review.wall.WallLabels
import dev.insight.review.wall.WallLinkSupport
import dev.insight.review.wall.WallReviewSupport
import dev.insight.review.wall.WallSyntax
import dev.insight.review.wall.WallView
import dev.insight.review.wall.wallRowSpans
import dev.insight.review.wall.wallSideExtents
import dev.insight.review.wall.wallTargetRow
import kotlinx.coroutines.CoroutineScope
import javax.swing.JPanel

/**
 * The Diffs wall page: the shared [WallView] showing one `git diff` block per changed file. Blocks are parsed once per snapshot
 * of the wall's files, so a rebuild that only brings summaries, or the files whose summary is being written, keeps them.
 */
internal class DiffsWallView(
    /** Opens [ReviewFile]'s native diff, at the line when one was double-clicked. */
    private val openDiff: (ReviewFile, WallLine?) -> Unit,
    /** Shown as a link when the wall holds a subset of the change. */
    showAllChanges: () -> Unit,
    /** Each file's chats, opened from the Chat tab on its block's right edge; without them blocks have no tab. */
    chats: WallChats? = null,
    /** The project the files' syntax highlighting is looked up for; highlighting still works without one for most file types. */
    private val project: Project? = null,
    /** Opens a file of the wall on a canvas session; null leaves the block menu without that item. */
    private val openOnCanvas: ((path: String, line: Int?) -> Unit)? = null,
    private val openOnWall: ((List<ReviewFile>, String) -> Unit)? = null,
    private val reviewDestinations: (() -> Map<dev.insight.context.ReviewDestination, () -> Unit>)? = null,
    /** Asks for summaries of files that have none; see [WallView]. Null leaves only files with a summary their Summary switch. */
    private val summaryActions: ContextSummaryActions? = null,
    /** Coroutine scope for background link rendering in summaries and chats. */
    scope: CoroutineScope? = null,
    /** Every changed file in the current comparison snapshot, so subset walls can pull in linked diff files. */
    private val allFiles: (() -> List<ReviewFile>)? = null,
    /** Optional summary tree for context picker actions on linked files. */
    private val summaryTree: (() -> ReviewSummaryTree?)? = null,
    /** Number of diff blocks loaded per chunk so large changes stay responsive. */
    loadChunk: Int = WALL_LOAD_CHUNK,
    /** Optional viewed/unviewed file tracking and filtering support. */
    review: WallReviewSupport?,
    /** Walks through a picked part of a file's diff; null leaves the context picker without it. */
    private val walkScope: ((ReviewFile, CodeContext) -> Unit)? = null,
) : Disposable {
    internal constructor(
        openDiff: (ReviewFile, WallLine?) -> Unit,
        showAllChanges: () -> Unit,
        chats: WallChats? = null,
        project: Project? = null,
        openOnCanvas: ((path: String, line: Int?) -> Unit)? = null,
        openOnWall: ((List<ReviewFile>, String) -> Unit)? = null,
        reviewDestinations: (() -> Map<dev.insight.context.ReviewDestination, () -> Unit>)? = null,
        summaryActions: ContextSummaryActions? = null,
        scope: CoroutineScope? = null,
        allFiles: (() -> List<ReviewFile>)? = null,
        summaryTree: (() -> ReviewSummaryTree?)? = null,
        loadChunk: Int = WALL_LOAD_CHUNK,
    ) : this(
        openDiff,
        showAllChanges,
        chats,
        project,
        openOnCanvas,
        openOnWall,
        reviewDestinations,
        summaryActions,
        scope,
        allFiles,
        summaryTree,
        loadChunk,
        null,
    )

    private val store: WallCardStore<ReviewFile> =
        WallCardStore(
            isDiffWall = true,
            addedSourceBadge = "not in diff",
            buildBlock = ::wallBlock,
            expandScopeBlock = { file, current, targetLine -> wallExpandDiffBlock(file, current, targetLine) },
            allFiles = allFiles,
            project = project,
            summaryTree = summaryTree,
            reviewDestinations = reviewDestinations,
            summaryActions = summaryActions,
            openOnWall = openOnWall?.let { open -> { srcs, title -> open(srcs.filterIsInstance<ReviewFile>(), title) } },
            openOnCanvas = openOnCanvas,
            currentDisplayedBlock = { path -> view.blocks.firstOrNull { it.block.path == path }?.block },
            onChanged = { view.show(it) },
        )

    val view: WallView =
        WallView(
            DIFFS_WALL_LABELS,
            openLine = ::openWallTarget,
            showAll = showAllChanges,
            chats = chats,
            highlighter = diffsWallHighlighter(project, store::scopeFileFor, store::addedSourceFor),
            openOnCanvas = openOnCanvas?.let { open -> { path -> open(path, null) } },
            onContext = project?.let { p -> { block, line, point -> showContext(p, block, line, point) } },
            summarize = summaryActions?.let { actions -> { path -> actions.generate(path, SummaryKind.FILE) } },
            cardWidthScale = 1.2,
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
            review = review?.let { r -> r.copy(canReview = { path -> !store.isAddedSource(path) && r.canReview(path) }) },
        ).also { Disposer.register(this, it) }
    val card: JPanel get() = view.card

    init {
        project?.let { p -> view.onContextAll = { point -> showContextAll(p, point) } }
    }

    /** Updates the wall after reviewed marks change in another view. */
    fun syncReviewed() = view.syncReviewed()

    private fun openWallTarget(
        path: String,
        line: WallLine?,
    ) {
        store.scopeFileFor(path)?.let {
            openDiff(it, line)
            return
        }
        val src = store.addedSourceFor(path) ?: return
        val p = project ?: return
        openReportFile(p, src.path, line?.new?.let { it..it }, absolutePath = src.absolutePath)
    }

    /** Opens the context picker for every file open on the wall: the whole wall as one change, or the file's own scopes for one. */
    private fun showContextAll(
        project: Project,
        point: RelativePoint,
    ) {
        val files = store.wallFiles()
        if (files.isEmpty()) return
        val data = contextData(files.first(), null, files, walk = files.size == 1)
        prepareContextPicker(project, point.component, point) {
            if (files.size == 1) {
                val file = files.first()
                val side = file.defaultSide
                reviewDiffPick(project, ContextOrigin.DIFFS_WALL, file, null, side, files, data)
            } else {
                val side = if (files.any { it.defaultSide == SourceSide.AFTER }) SourceSide.AFTER else SourceSide.BEFORE
                data.put(REVIEW_CONTEXT_FILES, files)
                ContextPick(ContextOrigin.DIFFS_WALL, listOf(changeScope(files, side)), data)
            }
        }
    }

    /** What the picker's actions need from the wall: its destinations, summaries, and ways to open or walk the picked scope. */
    private fun contextData(
        file: ReviewFile,
        number: Int?,
        contextFiles: List<ReviewFile>,
        walk: Boolean = true,
    ): ContextData {
        val data = ContextData()
        reviewDestinations?.invoke()?.let { data.put(ContextKeys.REVIEW_DESTINATIONS, it) }
        summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        openOnWall?.let { open ->
            data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context ->
                val paths = if (context.kind == dev.insight.context.ContextScopeKind.CHANGE) context.files.toSet() else setOf(file.path)
                val selected = contextFiles.filter { it.path in paths }
                if (selected.isNotEmpty()) open(selected, context.label)
            }
        }
        openOnCanvas?.let { open ->
            data.put(ContextKeys.OPEN_ON_CANVAS) { context ->
                context.path?.let { open(it, context.lines?.first ?: number) }
            }
        }
        if (walk) walkScope?.let { walkFn -> data.put(ContextKeys.WALK_SCOPE) { context -> walkFn(file, context) } }
        return data
    }

    /** Opens the context picker for a right-click on [block]: the diff scopes at the row, and the whole wall as one change. */
    private fun showContext(
        project: Project,
        block: WallBlock,
        line: WallLine?,
        point: RelativePoint,
    ) {
        val file = store.scopeFileFor(block.path)
        if (file != null) {
            val (side, number) = wallLineSide(line)
            val contextFiles = store.contextScopeFiles()
            val data = contextData(file, number, contextFiles)
            prepareContextPicker(project, point.component, point) {
                reviewDiffPick(project, ContextOrigin.DIFFS_WALL, file, number, side, contextFiles, data)
            }
            return
        }
        val added = store.addedSourceFor(block.path) ?: return
        val data = ContextData()
        reviewDestinations?.invoke()?.let { data.put(ContextKeys.REVIEW_DESTINATIONS, it) }
        val lineNumber = line?.new
        prepareContextPicker(project, point.component, point) {
            capturedSourcePick(project, ContextOrigin.DIFFS_WALL, added.path, added.absolutePath, added.text, lineNumber, data)
        }
    }

    internal fun revealContext(
        file: ReviewFile,
        context: CodeContext,
    ) {
        if (store.scopeFileFor(file.path)?.contentFingerprint != file.contentFingerprint || !view.ensurePathLoaded(file.path)) return
        val block = store.blockForPath(file.path) ?: return
        if (context.lines != null && block.hiddenLines > 0) {
            wallExpandDiffBlock(file, block, context.lines.first, side = context.side)?.let { expanded ->
                store.putExpandedBlock(file.path, expanded)
            }
        }
        val rows =
            view.blocks
                .firstOrNull { it.block.path == file.path }
                ?.block
                ?.lines
                .orEmpty()
        view.revealBlock(file.path, wallTargetRow(rows, context.lines, context.side))
    }

    /** Shows [content]; a new scope relays the blocks out, the same scope keeps where they were moved. */
    fun show(content: DiffsWallContent) = store.show(content.scope, content.files, content.summaries)

    override fun dispose() = Unit
}

/**
 * Colours a diff block from both whole sides of its file, or an added project source block from its source text.
 */
internal fun diffsWallHighlighter(
    project: Project?,
    file: (path: String) -> ReviewFile?,
): WallHighlighter = diffsWallHighlighter(project, file) { null }

internal fun diffsWallHighlighter(
    project: Project?,
    file: (path: String) -> ReviewFile?,
    source: (path: String) -> AddedWallSource?,
) = WallHighlighter { block ->
    val review = file(block.path)
    if (review != null) {
        val (lastBefore, lastAfter) = wallSideExtents(block.lines)
        if (lastBefore == 0 && lastAfter == 0) return@WallHighlighter null
        return@WallHighlighter {
            val before = WallSyntax.side(project, review.previousPath ?: review.path, review.before, lastBefore)
            val after = WallSyntax.side(project, review.path, review.after, lastAfter)
            if (before == null && after == null) null else wallRowSpans(block.lines, before, after)
        }
    }
    val added = source(block.path) ?: return@WallHighlighter null
    val last = wallSideExtents(block.lines).second
    if (last == 0) return@WallHighlighter null
    return@WallHighlighter {
        WallSyntax.side(project, added.path, added.text, last)?.let { wallRowSpans(block.lines, null, it) }
    }
}

/** The words and component names of the Diffs wall. */
internal val DIFFS_WALL_LABELS =
    WallLabels(
        id = "diffs-wall",
        header = { title, count -> "${ReviewVocabulary.DIFF.wallName} · $title · $count file${if (count == 1) "" else "s"}" },
        controls =
            """<html>Drag a block to move it; drag the empty canvas, or middle-drag anywhere, to pan<br>
        |Double-click a line, or press Enter on the active block, to open its diff<br>
        |${WALL_MENU_KEY}wheel or $WALL_MENU_KEY= / $WALL_MENU_KEY− zooms, ${WALL_MENU_KEY}0 resets to 100%, F or ${WALL_MENU_KEY}Shift+0 fits the whole wall<br>
        |Arrows, Page Up/Down, Space / Shift+Space and Home/End scroll; Shift scrolls sideways<br>
        |Click a block to focus and zoom in. Tab / Shift+Tab step through blocks<br>
        |The wheel and scroll keys use the focused block where it can scroll and the canvas on other axes<br>
        |Esc restores canvas navigation. Press Esc again to clear the current block<br>
        |Skim above the wall, or M, reads every file whole in one column<br>
        |Only unviewed above the wall hides viewed files<br>
        |Summaries above the wall shows every available summary above its diff, or hides them again<br>
        |Compact in a block's header, or C, caps a tall block; its diff scrolls inside<br>
        |Summary in a block's header shows the file's summary above its diff, writing it first when it has none<br>
        |Viewed in a block's header, or V, marks the file viewed or unviewed<br>
        |Chat on a block's right edge unfolds a chat about that file's diff; Esc in it folds it again<br>
        |Chat about these changes, above the wall, opens a chat about every diff it shows</html>
            """.trimMargin(),
        skimControls =
            WALL_SKIM_CONTROLS.replace(
                "</html>",
                "<br>Viewed in a header, or V, marks the file viewed or unviewed<br>Only unviewed above the wall hides viewed files</html>",
            ),
        showAll = "Show all changes",
        canvasChatLink = "Chat about these changes",
        canvasChatLinkTooltip = "Chat about every diff on the wall",
        emptyWall = "No changed files in this scope",
        emptyBlock = "No textual changes",
        hiddenLines = { count -> "⋯ $count more lines; double-click to open the diff" },
        expandTooltip = "Show the whole diff (C)",
        compactTooltip = "Cap the block's height; its diff scrolls inside (C)",
        bodyTooltip = "Hide this file's summary",
        summaryTooltip = "Show this file's summary above its diff",
        chatTabTooltip = "Chat about this file's diff",
        fileChat = { path ->
            WallChatText(
                title = "Chat · ${path.substringAfterLast('/')}",
                titleTooltip = "Ask about $path's diff; the rest of the change and project files are read when needed",
                placeholder = "Ask about this diff… (Enter sends)",
                historyTooltip = "Earlier chats about this file",
                newChatTooltip = "Start an independent chat about this file; earlier chats stay in the list",
            )
        },
        canvasChat =
            WallChatText(
                title = "Chat · all diffs on the wall",
                titleTooltip = "Ask about every diff on the wall; the rest of the change and project files are read when needed",
                placeholder = "Ask about these changes… (Enter sends)",
                historyTooltip = "Earlier chats about the wall's changes",
                newChatTooltip = "Start an independent chat about the wall's changes; earlier chats stay in the list",
            ),
    )

/** Opens [file]'s native diff, at [line] with it highlighted when the line has a number on a side that has text. */
internal fun openWallDiff(
    project: Project,
    file: ReviewFile,
    line: WallLine?,
    session: (() -> ReviewDiffSession?)? = null,
) {
    val evidence = wallDiffEvidence(file, line)
    if (evidence == null) {
        DiffManager.getInstance().showDiff(project, createDiffRequest(project, file, session))
        return
    }
    showDiffLines(project, file, LineTrace(file.path, file.path, "", emptyList(), listOf(evidence)), session)
}

/** The line of [file]'s native diff that wall row [line] stands for, or null to show the diff without highlighting one. */
internal fun wallDiffEvidence(
    file: ReviewFile,
    line: WallLine?,
): EvidenceLine? {
    if (line == null) return null
    // Without both sides the native diff shows the patch itself, whose lines are not the file's.
    if (file.before == null || file.after == null) return null
    val (side, number) =
        when {
            line.new != null -> LineSide.AFTER to line.new
            line.old != null -> LineSide.BEFORE to line.old
            else -> return null
        }
    return EvidenceLine(side, number, line.text.drop(1), line.text.firstOrNull() ?: ' ', diff = true)
}

/** The side and 1-based line of a wall row for the context picker: its new line, else its old line, else none (hunk headers, notes, padding). */
internal fun wallLineSide(line: WallLine?): Pair<SourceSide, Int?> =
    when {
        line?.new != null -> SourceSide.AFTER to line.new
        line?.old != null -> SourceSide.BEFORE to line.old
        else -> SourceSide.AFTER to null
    }
