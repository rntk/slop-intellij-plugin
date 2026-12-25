package dev.insight.review.wall

import com.intellij.openapi.project.Project
import dev.insight.context.ContextPick
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportProjectIndex
import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource
import dev.insight.review.FileSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.WallBlock
import dev.insight.review.WallScope
import dev.insight.review.ui.captureReportLinkContextPick
import dev.insight.review.ui.matchingReviewSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shared card store and [WallLinkHost] for wall views backed by [ReviewSource] snapshots
 * (`DiffsWallView` and `CodeWallView`), holding cached blocks, on-demand added scope/project
 * cards, and targeted line expansions.
 */
internal class WallCardStore<F : ReviewSource>(
    override val isDiffWall: Boolean,
    private val addedSourceBadge: String,
    private val buildBlock: (F) -> WallBlock,
    private val expandScopeBlock: (file: F, current: WallBlock, targetLine: Int) -> WallBlock?,
    private val allFiles: (() -> List<F>)? = null,
    private val project: Project? = null,
    private val summaryTree: (() -> ReviewSummaryTree?)? = null,
    private val reviewDestinations: (() -> Map<ReviewDestination, () -> Unit>)? = null,
    private val summaryActions: ContextSummaryActions? = null,
    private val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    private val openOnCanvas: ((path: String, line: Int?) -> Unit)? = null,
    private val currentDisplayedBlock: (path: String) -> WallBlock? = { null },
    private val onChanged: (WallContent) -> Unit,
) : WallLinkHost {
    private var files: List<F> = emptyList()
    private var filesByPath: Map<String, F> = emptyMap()
    private var currentScope: WallScope? = null
    private var currentSummaries: FileSummaries = FileSummaries()
    private val blockCache = mutableMapOf<String, Pair<F, WallBlock>>()
    private val addedScopeFiles = linkedMapOf<String, F>()
    private val addedSources = linkedMapOf<String, AddedWallSource>()
    private val expandedBlocks = mutableMapOf<String, WallBlock>()

    private fun previousPathOf(file: F): String? = (file as? PatchSource)?.previousPath

    fun snapshotFiles(): List<F> = allFiles?.invoke() ?: files

    fun scopeFileFor(path: String): F? = filesByPath[path] ?: addedScopeFiles[path]

    fun addedSourceFor(path: String): AddedWallSource? = addedSources[path]

    fun isAddedSource(path: String): Boolean = path in addedSources

    /** The files open on the wall: its scope's files and the cards added to it. */
    fun wallFiles(): List<F> = (files + addedScopeFiles.values).distinctBy { it.path }

    fun contextScopeFiles(): List<F> = (snapshotFiles() + addedScopeFiles.values).distinctBy { it.path }

    private fun baseBlockFor(file: F): WallBlock {
        val cached = blockCache[file.path]
        if (cached != null && cached.first == file) return cached.second
        return buildBlock(file).also { blockCache[file.path] = file to it }
    }

    fun blockForPath(path: String): WallBlock? {
        expandedBlocks[path]?.let { return it }
        filesByPath[path]?.let { return baseBlockFor(it) }
        addedScopeFiles[path]?.let { return baseBlockFor(it) }
        return addedSources[path]?.let { wallAddedSourceBlock(it.path, it.text, it.targetLine, badge = addedSourceBadge) }
    }

    private fun expandForTargetLine(
        path: String,
        current: WallBlock,
        targetLine: Int,
    ): WallBlock? {
        val scopeFile = scopeFileFor(path)
        if (scopeFile != null) return expandScopeBlock(scopeFile, current, targetLine)
        if (wallTargetRow(current.lines, targetLine..targetLine)?.exact == true) return null
        val expanded = wallExpandBlockForLine(current, targetLine)
        if (expanded !== current) return expanded
        if (current.hiddenLines <= current.more.size) return null
        val src = addedSources[path] ?: return null
        if (targetLine > MAX_ADDED_BLOCK_LINES) return null
        val maxSkim = minOf(MAX_ADDED_BLOCK_LINES, maxOf(WALL_MAX_SKIM_LINES, targetLine + 51))
        val larger = wallAddedSourceBlock(src.path, src.text, targetLine, addedSourceBadge, WALL_MAX_LINES, maxSkim)
        return larger.takeIf { it.lines.size > current.lines.size }
    }

    fun putExpandedBlock(
        path: String,
        block: WallBlock,
    ) {
        expandedBlocks[path] = block
        rebuildAndShow()
    }

    fun removeAdded(path: String) {
        val removed = addedScopeFiles.remove(path) != null || addedSources.remove(path) != null
        if (!removed) return
        expandedBlocks.remove(path)
        rebuildAndShow()
    }

    fun show(
        scope: WallScope,
        files: List<F>,
        summaries: FileSummaries,
    ) {
        val scopeChanged = scope != currentScope
        if (scopeChanged) {
            addedScopeFiles.clear()
            addedSources.clear()
            expandedBlocks.clear()
            blockCache.clear()
        }
        val basePaths = files.map { it.path }.toSet()
        val allByPath = (allFiles?.invoke() ?: files).associateBy { it.path }
        addedScopeFiles.entries
            .filter { (path, prev) -> path in basePaths || allByPath[path] != prev }
            .map { it.key }
            .forEach { expandedBlocks.remove(it) }
        addedScopeFiles.keys.retainAll { it !in basePaths && it in allByPath }
        addedScopeFiles.replaceAll { path, _ -> allByPath.getValue(path) }
        addedSources.keys.removeAll { it in basePaths || it in allByPath }
        expandedBlocks.keys.retainAll { it in basePaths || it in addedScopeFiles || it in addedSources }

        val oldByPath = filesByPath
        this.files = files
        filesByPath = files.associateBy { it.path }
        for ((path, f) in filesByPath) {
            if (oldByPath[path] != f) expandedBlocks.remove(path)
        }
        blockCache.keys.retainAll(filesByPath.keys + addedScopeFiles.keys)
        currentScope = scope
        currentSummaries = summaries
        rebuildAndShow()
    }

    fun toWallContent(): WallContent? {
        val scope = currentScope ?: return null
        val allPaths =
            buildList(files.size + addedScopeFiles.size + addedSources.size) {
                files.forEach { add(it.path) }
                addedScopeFiles.keys.forEach { add(it) }
                addedSources.keys.forEach { add(it) }
            }
        return WallContent(
            scope = scope,
            blocks = emptyList(),
            summaries = currentSummaries,
            allPaths = allPaths,
            blockFor = ::blockForPath,
        )
    }

    private fun rebuildAndShow() {
        toWallContent()?.let(onChanged)
    }

    override fun scopePaths(): List<String> = snapshotFiles().map { it.path }

    override fun previousPaths(): Map<String, String> =
        (files + addedScopeFiles.values + snapshotFiles())
            .mapNotNull { f ->
                previousPathOf(f)?.takeIf { it != f.path }?.let { it to f.path }
            }.toMap()

    override fun wallPathFor(
        path: String,
        absolutePath: String?,
    ): String {
        val normAbs = absolutePath?.let(ReportProjectIndex::normalizeAbsPath)
        val all = snapshotFiles()
        if (normAbs != null) {
            all
                .firstOrNull { it.absolutePath.isNotBlank() && ReportProjectIndex.normalizeAbsPath(it.absolutePath) == normAbs }
                ?.let { return it.path }
            addedSources.values
                .firstOrNull {
                    !it.absolutePath.isNullOrBlank() &&
                        ReportProjectIndex.normalizeAbsPath(it.absolutePath) == normAbs
                }?.let { return it.path }
        }
        val norm = normalizeWallPath(path)
        all.firstOrNull { normalizeWallPath(it.path) == norm }?.let { return it.path }
        all.firstOrNull { previousPathOf(it)?.let(::normalizeWallPath) == norm }?.let { return it.path }
        return norm
    }

    override fun ensureCard(
        path: String,
        absolutePath: String?,
        lines: IntRange?,
    ): String? {
        val all = snapshotFiles()
        val matching =
            matchingReviewSource(all, path, absolutePath)?.let { match -> all.firstOrNull { it === match } }
                ?: all.firstOrNull { previousPathOf(it)?.let(::normalizeWallPath) == normalizeWallPath(path) }
                ?: return null
        val inBase = matching.path in filesByPath
        if (!inBase) addedScopeFiles[matching.path] = matching
        val expanded =
            lines?.first?.let { target ->
                val current = expandedBlocks[matching.path] ?: baseBlockFor(matching)
                expandForTargetLine(matching.path, current, target)
            }
        if (expanded != null) expandedBlocks[matching.path] = expanded
        if (!inBase || expanded != null) rebuildAndShow()
        return matching.path
    }

    override suspend fun loadProjectSource(
        path: String,
        absolutePath: String?,
        lines: IntRange?,
    ): AddedWallSource? = project?.let { p -> withContext(Dispatchers.IO) { readAddedWallSource(p, path, absolutePath, lines) } }

    override fun addProjectSource(source: AddedWallSource): String? {
        addedSources[source.path] = source
        expandedBlocks.remove(source.path)
        rebuildAndShow()
        return source.path
    }

    override fun ensureLineLoaded(
        path: String,
        targetLine: Int,
    ): Boolean {
        val current = currentDisplayedBlock(path) ?: blockForPath(path) ?: return false
        val expanded = expandForTargetLine(path, current, targetLine) ?: return false
        expandedBlocks[path] = expanded
        rebuildAndShow()
        return true
    }

    override fun isAddedCard(path: String): Boolean = path in addedScopeFiles || path in addedSources

    override fun captureContextPick(
        link: ReportLink,
        path: String,
        absolutePath: String?,
    ): (() -> ContextPick?)? {
        val p = project ?: return null
        return captureReportLinkContextPick(
            p,
            link.kind,
            path,
            link.lines,
            reviewFiles = snapshotFiles(),
            summaryTree = summaryTree?.invoke(),
            reviewDestinations = reviewDestinations?.invoke().orEmpty(),
            summaryActions = summaryActions,
            openOnWall = openOnWall,
            openOnCanvas = openOnCanvas?.let { open -> { node -> open(node.path, node.lines?.first) } },
            absolutePath = absolutePath,
        )
    }
}
