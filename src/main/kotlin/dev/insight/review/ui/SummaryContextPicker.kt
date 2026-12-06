package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.awt.RelativePoint
import dev.insight.agent.SourceSide
import dev.insight.codereview.DeepTopicSource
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
import dev.insight.diff.ReviewFile
import dev.insight.review.OutlineDeclaration
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import dev.insight.review.TreeRailCard
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.ErrorHandlingSide
import dev.insight.review.errors.ErrorSiteSource
import dev.insight.review.errors.errorSourceText
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

private fun addReviewContextItem(
    menu: JPopupMenu,
    project: Project,
    at: RelativePoint? = null,
    prepare: () -> ContextPick?,
) {
    menu.add(
        JMenuItem("Context…").apply {
            name = "summary-action:Context"
            addActionListener {
                // Entry items can be moved into a lazy popup or merged into a summary's text menu.
                val owner = (parent as? JPopupMenu)?.invoker as? JComponent ?: return@addActionListener
                prepareContextPicker(project, owner, at ?: RelativePoint.getSouthWestOf(owner), prepare)
            }
        },
    )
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
    occurrence: ErrorHandlingRange? = null,
) {
    if (project == null) return
    val paths = node.files.toHashSet()
    val files = sources.filter { it.path in paths }.distinctBy { it.path }
    if (files.isEmpty()) return
    addReviewContextItem(menu, project, at) {
        val data = ContextData()
        if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)
        summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        if (files.size > 1) data.put(ContextKeys.LINKED_FILES, files.map { LinkedFile(it.path, it.absolutePath) })
        putReviewWallOpeners(data, files, openOnWall)
        openOnCanvas?.takeIf { files.size == 1 }?.let { open ->
            data.put(ContextKeys.OPEN_ON_CANVAS) { context -> open(node.copy(lines = context.lines ?: node.lines)) }
        }
        val scopes =
            if (occurrence != null && files.size == 1) {
                errorOccurrencePickerScopes(project, files.single(), occurrence, data)
            } else {
                summaryPickerScopes(project, node, files, data, declaration)
            }
        ContextPick(ContextOrigin.OTHER, scopes, data)
    }
}

/** Adds a Context picker item for an Error Topics entry (a topic group or single error-handling site). */
internal fun addErrorTopicContextItem(
    menu: JPopupMenu,
    project: Project?,
    label: String,
    sites: List<ErrorSiteSource>,
    sourcesByPath: Map<String, ReviewSource>,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
) {
    if (project == null || sites.none { it.file.path in sourcesByPath }) return
    addReviewContextItem(menu, project) {
        errorTopicContextPick(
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

/** Builds the Context picker scopes and extras for an Error Topics entry covering [sites]. */
internal fun errorTopicContextPick(
    project: Project,
    label: String,
    sites: List<ErrorSiteSource>,
    sourcesByPath: Map<String, ReviewSource>,
    openOnCanvas: ((SummaryNode) -> Unit)? = null,
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    reviewDestinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    summaryActions: ContextSummaryActions? = null,
): ContextPick? {
    val firstSiteByPath = LinkedHashMap<String, ErrorSiteSource>()
    for (site in sites) firstSiteByPath.putIfAbsent(site.file.path, site)
    val files = firstSiteByPath.keys.mapNotNull(sourcesByPath::get)
    if (files.isEmpty()) return null

    val data = ContextData()
    if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)
    summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    putReviewWallOpeners(data, files, openOnWall)

    if (files.size > 1) {
        data.put(
            ContextKeys.LINKED_FILES,
            files.map { file ->
                val range = firstSiteByPath[file.path]?.range
                LinkedFile(file.path, file.absolutePath, range?.let { it.startLine..it.endLine })
            },
        )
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
            errorOccurrencePickerScopes(project, file, singleSite.range, data)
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
        data.put(
            ContextKeys.LINKED_FILES,
            files.map { file ->
                val range = firstUnitByPath[file.path]?.lines
                LinkedFile(file.path, file.absolutePath, range)
            },
        )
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
    data.put(ContextKeys.LINKED_FILES, files.map { LinkedFile(it.path, it.absolutePath) })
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

private fun putReviewWallOpeners(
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

private fun singleFilePickerScopes(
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
                                    capContext(
                                        text
                                            .lineSequence()
                                            .drop(lines.first - 1)
                                            .take(lines.last - lines.first + 1)
                                            .joinToString("\n"),
                                    ),
                                ),
                            ) +
                                source.candidates
                        else -> source.candidates
                    }
                }.orEmpty()
    }

internal fun errorOccurrencePickerScopes(
    project: Project,
    file: ReviewSource,
    occurrence: ErrorHandlingRange,
    data: ContextData,
): List<CodeContext> {
    val lines = occurrence.startLine..occurrence.endLine
    val side =
        when {
            file !is PatchSource -> SourceSide.CURRENT
            occurrence.side == ErrorHandlingSide.BEFORE || file.after == null -> SourceSide.BEFORE
            else -> SourceSide.AFTER
        }
    val text = errorSourceText(file, occurrence.side)
    val excerpt =
        text
            ?.lineSequence()
            ?.drop(lines.first - 1)
            ?.take(lines.last - lines.first + 1)
            ?.joinToString("\n")
            ?: occurrence.summary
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
