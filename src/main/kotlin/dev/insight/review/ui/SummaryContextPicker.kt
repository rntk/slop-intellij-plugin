package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.ui.awt.RelativePoint
import dev.insight.InsightBundle
import dev.insight.agent.SourceSide
import dev.insight.codereview.DeepTopicSource
import dev.insight.context.CAPTURED_SOURCES
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ContextSymbol
import dev.insight.context.LinkedFile
import dev.insight.context.ReviewDestination
import dev.insight.context.SymbolSpan
import dev.insight.context.capContext
import dev.insight.context.capturedSourcePick
import dev.insight.context.directoryScope
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.context.reviewFilesPreview
import dev.insight.context.sourceSymbolScope
import dev.insight.diff.REVIEW_CONTEXT_FILES
import dev.insight.diff.ReviewFile
import dev.insight.review.OutlineDeclaration
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import dev.insight.review.TreeRailCard
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructSiteSource
import dev.insight.review.constructs.constructSourceText
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

internal fun addReviewContextItem(
    menu: JPopupMenu,
    project: Project,
    at: RelativePoint? = null,
    prepare: () -> ContextPick?,
) {
    menu.add(
        JMenuItem(InsightBundle.message("action.Insight.PickContext.text")).apply {
            name = "summary-action:Context"
            val pick = { owner: JComponent, anchor: RelativePoint -> prepareContextPicker(project, owner, anchor, prepare) }
            putClientProperty(CONTEXT_PICK, pick)
            addActionListener {
                // Entry items can be moved into a lazy popup or merged into a summary's text menu.
                val owner = (parent as? JPopupMenu)?.invoker as? JComponent ?: return@addActionListener
                pick(owner, at ?: getClientProperty(CONTEXT_AT) as? RelativePoint ?: RelativePoint.getSouthWestOf(owner))
            }
        },
    )
}

private val CONTEXT_PICK = Key.create<(JComponent, RelativePoint) -> Unit>("insight.context.pick")
private val CONTEXT_AT = Key.create<RelativePoint>("insight.context.at")

/**
 * Makes the Context items of [menu] open their picker at [at], where the pointer was, instead of at the corner of the view
 * showing the menu. For menus built by hosts that do not know the pointer.
 */
internal fun JPopupMenu.anchorContextItems(at: RelativePoint?) {
    if (at == null) return
    for (item in components) if (item is JMenuItem && item.getClientProperty(CONTEXT_PICK) != null) item.putClientProperty(CONTEXT_AT, at)
}

/** Opens the Context picker of this menu's Context item over [owner] at [at], as choosing it would; false when it has none. */
internal fun JPopupMenu.pickContext(
    owner: JComponent,
    at: RelativePoint,
): Boolean {
    for (item in components) {
        @Suppress("UNCHECKED_CAST")
        val pick = (item as? JMenuItem)?.getClientProperty(CONTEXT_PICK) as? ((JComponent, RelativePoint) -> Unit) ?: continue
        pick(owner, at)
        return true
    }
    return false
}

/** Summary headings keep their evidence snapshots when moving into the shared context hub. */
internal fun addSummaryContextItem(
    menu: JPopupMenu,
    project: Project?,
    node: SummaryNode,
    sources: List<ReviewSource>,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
    declaration: OutlineDeclaration? = null,
    at: RelativePoint? = null,
    occurrence: ConstructRange? = null,
) {
    if (project == null) return
    if (summaryContextFiles(node, sources).isEmpty()) return
    addReviewContextItem(menu, project, at) {
        summaryContextPick(project, node, sources, openOnCanvas, openOnWall, reviewDestinations, summaryActions, declaration, occurrence)
    }
}

private fun summaryContextFiles(
    node: SummaryNode,
    sources: List<ReviewSource>,
): List<ReviewSource> {
    val paths = node.files.toHashSet()
    return sources.filter { it.path in paths }.distinctBy { it.path }
}

/** Builds the Context picker's scopes and extras for [node]'s summary, from the evidence snapshots in [sources]; null when it has none. */
internal fun summaryContextPick(
    project: Project,
    node: SummaryNode,
    sources: List<ReviewSource>,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
    declaration: OutlineDeclaration? = null,
    occurrence: ConstructRange? = null,
): ContextPick? {
    val files = summaryContextFiles(node, sources)
    if (files.isEmpty()) return null
    val data = ContextData()
    if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)
    summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    if (files.size > 1) putReviewSources(data, files)
    putReviewWallOpeners(data, files, openOnWall)
    openOnCanvas?.takeIf { files.size == 1 }?.let { open ->
        data.put(ContextKeys.OPEN_ON_CANVAS) { context -> open(node.copy(lines = context.lines ?: node.lines)) }
    }
    val scopes =
        if (occurrence != null && files.size == 1) {
            constructOccurrencePickerScopes(project, files.single(), occurrence, data)
        } else {
            summaryPickerScopes(project, node, files, data, declaration)
        }
    return ContextPick(ContextOrigin.OTHER, scopes, data)
}

/**
 * A Context… item whose picker opens over [owner] at [at]. For menus whose items sit in a submenu or are read after the menu
 * closed, where the item's own popup no longer names a component that is still showing.
 */
internal fun contextMenuItem(
    text: String,
    project: Project,
    owner: JComponent,
    at: RelativePoint,
    prepare: () -> ContextPick?,
): JMenuItem =
    JMenuItem(text).apply {
        name = "summary-action:Context"
        addActionListener { prepareContextPicker(project, owner, at, prepare) }
    }

/** Adds a Context picker item for a Constructs topics entry (a topic group or single construct occurrence). */
internal fun addConstructTopicContextItem(
    menu: JPopupMenu,
    project: Project?,
    label: String,
    sites: List<ConstructSiteSource>,
    sourcesByPath: Map<String, ReviewSource>,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
) {
    if (project == null || sites.none { it.file.path in sourcesByPath }) return
    addReviewContextItem(menu, project) {
        constructTopicContextPick(
            project,
            label,
            sites,
            sourcesByPath,
            openOnCanvas,
            openOnWall,
            reviewDestinations,
            summaryActions,
        )
    }
}

/** Builds the Context picker scopes and extras for a Constructs topics entry covering [sites]. */
internal fun constructTopicContextPick(
    project: Project,
    label: String,
    sites: List<ConstructSiteSource>,
    sourcesByPath: Map<String, ReviewSource>,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
): ContextPick? {
    val firstSiteByPath = LinkedHashMap<String, ConstructSiteSource>()
    for (site in sites) firstSiteByPath.putIfAbsent(site.file.path, site)
    val files = firstSiteByPath.keys.mapNotNull(sourcesByPath::get)
    if (files.isEmpty()) return null

    val data = ContextData()
    if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)
    summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    putReviewWallOpeners(data, files, openOnWall)

    if (files.size > 1) {
        putReviewSources(data, files) { file -> firstSiteByPath[file.path]?.range?.let { it.startLine..it.endLine } }
        val scope =
            CodeContext(
                ContextScopeKind.CHANGE,
                label,
                null,
                null,
                null,
                SourceSide.CURRENT,
                reviewFilesPreview(files),
                files.all { it is PatchSource },
                files = files.map { it.path },
            )
        return ContextPick(ContextOrigin.OTHER, listOf(scope), data)
    }

    val file = files.single()
    val singleSite = sites.singleOrNull()
    val siteLines = singleSite?.range?.let { it.startLine..it.endLine }
    if (openOnCanvas != null) {
        val fileNode = fileContextNode(file, siteLines)
        data.put(ContextKeys.OPEN_ON_CANVAS) { context -> openOnCanvas(fileNode.copy(lines = context.lines ?: fileNode.lines)) }
    }

    val scopes =
        if (singleSite == null) {
            singleFilePickerScopes(project, file, data)
        } else {
            constructOccurrencePickerScopes(project, file, singleSite.range, data)
        }
    return if (scopes.isEmpty()) null else ContextPick(ContextOrigin.OTHER, scopes, data)
}

/** Adds a Context picker item for a Deep Topics entry (a topic group or single symbol). */
internal fun addDeepTopicContextItem(
    menu: JPopupMenu,
    project: Project?,
    label: String,
    units: List<DeepTopicSource>,
    sourcesByPath: Map<String, ReviewSource>,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
) {
    if (project == null || units.none { it.filePath in sourcesByPath }) return
    addReviewContextItem(menu, project) {
        deepTopicContextPick(
            project,
            label,
            units,
            sourcesByPath,
            openOnCanvas,
            openOnWall,
            reviewDestinations,
            summaryActions,
        )
    }
}

/** Builds the Context picker scopes and extras for a Deep Topics entry covering [units]. */
internal fun deepTopicContextPick(
    project: Project,
    label: String,
    units: List<DeepTopicSource>,
    sourcesByPath: Map<String, ReviewSource>,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
): ContextPick? {
    val firstUnitByPath = LinkedHashMap<String, DeepTopicSource>()
    for (unit in units) firstUnitByPath.putIfAbsent(unit.filePath, unit)
    val files = firstUnitByPath.keys.mapNotNull(sourcesByPath::get)
    if (files.isEmpty()) return null

    val data = ContextData()
    if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)
    summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    putReviewWallOpeners(data, files, openOnWall)

    if (files.size > 1) {
        putReviewSources(data, files) { file -> firstUnitByPath[file.path]?.lines }
        val scope =
            CodeContext(
                ContextScopeKind.CHANGE,
                label,
                null,
                null,
                null,
                SourceSide.CURRENT,
                reviewFilesPreview(files),
                false,
                files = files.map { it.path },
            )
        return ContextPick(ContextOrigin.OTHER, listOf(scope), data)
    }

    val file = files.single()
    val singleUnit = units.singleOrNull()
    if (openOnCanvas != null) {
        val fileNode = fileContextNode(file, singleUnit?.lines)
        data.put(ContextKeys.OPEN_ON_CANVAS) { context -> openOnCanvas(fileNode.copy(lines = context.lines ?: fileNode.lines)) }
    }

    val fileScopes = singleFilePickerScopes(project, file, data, singleUnit?.lines)
    val scopes =
        if (singleUnit != null && singleUnit.symbolKind != null) {
            val symbol =
                ContextSymbol(
                    singleUnit.qualifiedName.substringAfterLast('.'),
                    singleUnit.qualifiedName,
                    singleUnit.symbolKind.unit,
                )
            val symbolScope =
                CodeContext(
                    ContextScopeKind.SYMBOL,
                    "${singleUnit.symbolKind.unit.replaceFirstChar { it.titlecase() }} ${singleUnit.qualifiedName}",
                    singleUnit.filePath,
                    singleUnit.absolutePath,
                    singleUnit.lines,
                    SourceSide.CURRENT,
                    capContext(singleUnit.text.orEmpty()),
                    symbol = symbol,
                )
            val remaining = fileScopes.filterNot { it.kind == ContextScopeKind.SYMBOL && it.lines == singleUnit.lines }
            listOf(symbolScope) + remaining
        } else {
            fileScopes
        }
    return if (scopes.isEmpty()) null else ContextPick(ContextOrigin.OTHER, scopes, data)
}

internal fun fileContextNode(
    file: ReviewSource,
    lines: IntRange? = null,
): SummaryNode =
    SummaryNode(
        id = 0,
        kind = SummaryKind.FILE,
        path = file.path,
        label = file.path.substringAfterLast('/'),
        parent = null,
        children = emptyList(),
        files = listOf(file.path),
        key = "file:${file.path}",
        identity = "file:${file.path}",
        file = file,
        lines = lines,
    )

/** Adds a Context picker item for a Tree board Topic or Group [card] and its visible [sources]. */
internal fun addTreeRailCardContextItem(
    menu: JPopupMenu,
    project: Project?,
    card: TreeRailCard,
    sources: List<ReviewSource>,
    tree: ReviewSummaryTree? = null,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
    at: RelativePoint? = null,
) {
    if (project == null || sources.none { it.path in card.files }) return
    addReviewContextItem(menu, project, at) {
        treeRailCardContextPick(
            project,
            card,
            sources,
            tree,
            openOnCanvas,
            openOnWall,
            reviewDestinations,
            summaryActions,
        )
    }
}

/** Builds the Context picker scopes and extras for a Tree board Topic or Group [card] scoped to [sources]. */
internal fun treeRailCardContextPick(
    project: Project,
    card: TreeRailCard,
    sources: List<ReviewSource>,
    tree: ReviewSummaryTree? = null,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
): ContextPick? {
    val sourcesByPath = sources.associateBy { it.path }
    val files = card.files.mapNotNull(sourcesByPath::get)
    if (files.isEmpty()) return null
    val data = ContextData()
    if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)
    summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    putReviewSources(data, files)
    putReviewWallOpeners(data, files, openOnWall)
    val single = files.singleOrNull()
    if (openOnCanvas != null && single != null) {
        tree?.scopeNode(single.path, SummaryKind.FILE)?.let { node ->
            data.put(ContextKeys.OPEN_ON_CANVAS) { context -> openOnCanvas(node.copy(lines = context.lines ?: node.lines)) }
        }
    }
    val topicScope =
        CodeContext(
            ContextScopeKind.CHANGE,
            card.fullPath,
            null,
            null,
            null,
            SourceSide.CURRENT,
            reviewFilesPreview(files),
            files.all { it is PatchSource },
            files = files.map { it.path },
        )
    val scopes =
        if (single != null) {
            singleFilePickerScopes(project, single, data).ifEmpty { listOf(topicScope) }
        } else {
            listOf(topicScope)
        }
    return ContextPick(ContextOrigin.OTHER, scopes, data)
}

/**
 * Carries the review [files] of a pick into [data]: their paths as linked files (with an optional line range from [lines]), and
 * the captured diffs among them, so actions such as Git see the review's comparison and the old path of a rename. For a single
 * diff, [singleFilePickerScopes] replaces the captured diffs with that file.
 */
internal fun putReviewSources(
    data: ContextData,
    files: List<ReviewSource>,
    lines: (ReviewSource) -> IntRange? = { null },
) {
    data.put(ContextKeys.LINKED_FILES, files.map { LinkedFile(it.path, it.absolutePath, lines(it)) })
    val diffs = files.filterIsInstance<ReviewFile>()
    if (diffs.isNotEmpty()) data.put(REVIEW_CONTEXT_FILES, diffs)
    // Exports read the captured code, as the picker previews it, rather than the file as it is now. Texts are read only
    // when an export asks: a spilled text costs disk reads and inflation, and a whole scope's texts may not fit the heap.
    val sources = files.filter { it !is PatchSource }.associateBy { it.path }
    if (sources.isNotEmpty()) data.put(CAPTURED_SOURCES) { path -> sources[path]?.text }
}

internal fun putReviewWallOpeners(
    data: ContextData,
    files: List<ReviewSource>,
    openOnWall: ((List<ReviewSource>, String) -> Unit)?,
) {
    if (openOnWall == null) return
    val diffFiles = files.filterIsInstance<ReviewFile>()
    if (diffFiles.isNotEmpty()) {
        data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context ->
            val paths = context.files.toSet()
            val selected = diffFiles.filter { it.path in paths }
            if (selected.isNotEmpty()) openOnWall(selected, context.label)
        }
    }
    val codeFiles = files.filter { it !is ReviewFile && it !is PatchSource }
    if (codeFiles.isNotEmpty()) {
        data.put(ContextKeys.OPEN_ON_CODE_WALL) { context ->
            val paths = context.files.toSet()
            val selected = codeFiles.filter { it.path in paths }
            if (selected.isNotEmpty()) openOnWall(selected, context.label)
        }
    }
}

internal fun summaryPickerScopes(
    project: Project,
    node: SummaryNode,
    files: List<ReviewSource>,
    data: ContextData,
    declaration: OutlineDeclaration? = null,
): List<CodeContext> {
    val directory = !node.isTopicBranch && node.kind in setOf(SummaryKind.ROOT, SummaryKind.DIRECTORY)
    val file = files.singleOrNull()
    if (file == null) {
        return listOf(
            if (directory) {
                directoryScope(node.path, files)
            } else {
                CodeContext(
                    ContextScopeKind.CHANGE,
                    "${files.size} files",
                    null,
                    null,
                    null,
                    SourceSide.CURRENT,
                    reviewFilesPreview(files),
                    files.all { it is PatchSource },
                    files = files.map { it.path },
                )
            },
        )
    }
    val candidates = singleFilePickerScopes(project, file, data, node.lines, declaration)
    return if (directory) listOf(directoryScope(node.path, files)) + candidates else candidates
}

internal fun singleFilePickerScopes(
    project: Project,
    file: ReviewSource,
    data: ContextData,
    lines: IntRange? = null,
    declaration: OutlineDeclaration? = null,
): List<CodeContext> =
    when (file) {
        is ReviewFile ->
            reviewDiffPick(
                project,
                ContextOrigin.OTHER,
                file,
                lines?.first,
                if (file.after == null) SourceSide.BEFORE else SourceSide.AFTER,
                listOf(file),
                data,
            ).candidates
        is PatchSource ->
            listOf(
                CodeContext(
                    ContextScopeKind.FILE_DIFF,
                    "File diff",
                    file.path,
                    file.absolutePath,
                    null,
                    SourceSide.AFTER,
                    capContext(file.patch),
                    true,
                ),
            )
        else ->
            file.text
                ?.let { text ->
                    val source = capturedSourcePick(project, ContextOrigin.OTHER, file.path, file.absolutePath, text, lines?.first, data)
                    when {
                        declaration != null -> {
                            val symbol =
                                ContextSymbol(
                                    declaration.name,
                                    null,
                                    declaration.symbolKind?.name?.lowercase() ?: declaration.kind.unit,
                                )
                            listOf(
                                sourceSymbolScope(
                                    file.path,
                                    file.absolutePath,
                                    text,
                                    SymbolSpan(symbol, declaration.lines),
                                    declaration.offsets,
                                ),
                            ) +
                                source.candidates
                        }
                        lines != null ->
                            listOf(
                                CodeContext(
                                    ContextScopeKind.SELECTION,
                                    "Summary source",
                                    file.path,
                                    file.absolutePath,
                                    lines,
                                    SourceSide.CURRENT,
                                    capContext(lineExcerpt(text, lines)),
                                ),
                            ) +
                                source.candidates
                        else -> source.candidates
                    }
                }.orEmpty()
    }

internal fun constructOccurrencePickerScopes(
    project: Project,
    file: ReviewSource,
    occurrence: ConstructRange,
    data: ContextData,
): List<CodeContext> {
    val lines = occurrence.startLine..occurrence.endLine
    val side = errorOccurrenceSourceSide(file is PatchSource, occurrence.side, hasAfter = (file as? PatchSource)?.after != null)
    val text = constructSourceText(file, occurrence.side)
    val excerpt = text?.let { lineExcerpt(it, lines) } ?: occurrence.summary
    val scope =
        CodeContext(
            ContextScopeKind.SELECTION,
            "${occurrence.kind.label}: ${occurrence.label}",
            file.path,
            file.absolutePath,
            lines,
            side,
            capContext(excerpt),
        )
    val candidates =
        when (file) {
            is ReviewFile -> reviewDiffPick(project, ContextOrigin.OTHER, file, lines.first, side, listOf(file), data).candidates
            is PatchSource ->
                listOf(
                    CodeContext(
                        ContextScopeKind.FILE_DIFF,
                        "File diff",
                        file.path,
                        file.absolutePath,
                        null,
                        side,
                        capContext(file.patch),
                        true,
                    ),
                )
            else ->
                text
                    ?.let {
                        capturedSourcePick(project, ContextOrigin.OTHER, file.path, file.absolutePath, it, lines.first, data).candidates
                    }.orEmpty()
        }
    return listOf(scope) + candidates
}
