package dev.insight.review.ui

import com.intellij.openapi.application.readAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.SUMMARY_SOURCE_TEXT
import dev.insight.context.capContext
import dev.insight.context.defaultScopeIndex
import dev.insight.context.directoryScope
import dev.insight.context.reviewDiffPick
import dev.insight.context.sourceScopes
import dev.insight.context.symbolsForCapturedText
import dev.insight.core.codeScopeRoots
import dev.insight.core.readSynchronously
import dev.insight.linkedtext.ReportProjectIndex
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.findReportSourceFile
import dev.insight.model.PatchSource
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.SummaryNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Captures review action eligibility before resolving the link in a background read action. */
internal fun captureReportLinkContextPick(
    project: Project,
    kind: ReportTargetKind,
    path: String,
    lines: IntRange?,
    reviewFiles: List<ReviewSource>,
    summaryTree: ReviewSummaryTree?,
    reviewDestinations: Map<ReviewDestination, () -> Unit>,
    summaryActions: ContextSummaryActions?,
    openOnWall: ((List<ReviewSource>, String) -> Unit)?,
    openOnCanvas: ((SummaryNode) -> Unit)?,
    absolutePath: String? = null,
): () -> ContextPick? {
    if (project.isDisposed) return { null }
    val source = if (kind == ReportTargetKind.FILE) matchingReviewSource(reviewFiles, path, absolutePath) else null
    val actions = if (source is ReviewFile) summaryActions?.takeIf { it.matchesDiff(source) } else summaryActions
    return prepare@{
        if (project.isDisposed) return@prepare null
        when (kind) {
            ReportTargetKind.EXTERNAL_URL, ReportTargetKind.SYMBOL -> null
            ReportTargetKind.FILE ->
                buildFileContextPick(
                    project,
                    path,
                    lines,
                    source,
                    reviewFiles,
                    summaryTree,
                    reviewDestinations,
                    actions,
                    openOnWall,
                    openOnCanvas,
                    absolutePath,
                )
            ReportTargetKind.DIRECTORY ->
                buildDirectoryContextPick(
                    project,
                    path,
                    reviewFiles,
                    summaryTree,
                    reviewDestinations,
                    actions,
                    openOnWall,
                    absolutePath,
                )
        }
    }
}

internal fun matchingReviewSource(
    reviewFiles: List<ReviewSource>,
    path: String,
    absolutePath: String?,
): ReviewSource? {
    val normAbs = absolutePath?.let(ReportProjectIndex::normalizeAbsPath)
    if (normAbs != null) {
        reviewFiles
            .firstOrNull { rf ->
                rf.absolutePath.isNotBlank() && ReportProjectIndex.normalizeAbsPath(rf.absolutePath) == normAbs
            }?.let { return it }
    }
    return reviewFiles.firstOrNull { it.path == path }
}

private fun buildFileContextPick(
    project: Project,
    path: String,
    lines: IntRange?,
    reviewSource: ReviewSource?,
    reviewFiles: List<ReviewSource>,
    summaryTree: ReviewSummaryTree?,
    reviewDestinations: Map<ReviewDestination, () -> Unit>,
    summaryActions: ContextSummaryActions?,
    openOnWall: ((List<ReviewSource>, String) -> Unit)?,
    openOnCanvas: ((SummaryNode) -> Unit)?,
    absolutePath: String?,
): ContextPick? {
    val effectiveAbs = absolutePath ?: reviewSource?.absolutePath?.takeIf { it.isNotBlank() }
    val vf = findReportSourceFile(project, reviewSource?.path ?: path, effectiveAbs)
    val data = ContextData()
    vf?.let { data.put(ContextKeys.VIRTUAL_FILE, it) }
    if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)

    if (reviewSource is ReviewFile) {
        val side = reviewSource.defaultSide
        val allDiffs = reviewFiles.filterIsInstance<ReviewFile>()
        val sideText = (if (side == SourceSide.BEFORE) reviewSource.before else reviewSource.after).orEmpty()
        val liveText = vf?.let(::readVirtualFileText).orEmpty()
        val lineBasis = sideText.ifEmpty { liveText }
        val clamped = if (lineBasis.isNotEmpty()) clampLineRange(lines, lineBasis) else null
        summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        openOnWall?.let { open ->
            data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context ->
                val selected = allDiffs.filter { it.path in context.files.toSet() }
                if (selected.isNotEmpty()) open(selected, context.label)
            }
        }
        if (openOnCanvas != null) {
            val baseNode =
                summaryTree?.scopeNode(reviewSource.path, SummaryKind.FILE)
                    ?: SummaryNode(
                        id = -1,
                        kind = SummaryKind.FILE,
                        path = reviewSource.path,
                        label = reviewSource.path.substringAfterLast('/'),
                        parent = null,
                        children = emptyList(),
                        files = listOf(reviewSource.path),
                        key = "file:${reviewSource.path}",
                        identity = "file:${reviewSource.path}",
                        file = reviewSource,
                    )
            data.put(ContextKeys.OPEN_ON_CANVAS) { context ->
                openOnCanvas(baseNode.copy(lines = context.lines ?: clamped))
            }
        }
        val pick = reviewDiffPick(project, ContextOrigin.OTHER, reviewSource, clamped?.first, side, allDiffs, data)
        val scopes =
            if (clamped != null && clamped.first < clamped.last && lineBasis.isNotEmpty()) {
                val selectionText = sliceLines(lineBasis, clamped)
                val selectionScope =
                    CodeContext(
                        ContextScopeKind.SELECTION,
                        "Lines ${clamped.first}-${clamped.last}",
                        reviewSource.path,
                        reviewSource.absolutePath,
                        clamped,
                        side,
                        capContext(selectionText),
                    )
                listOf(selectionScope) + pick.candidates
            } else {
                pick.candidates
            }
        return ContextPick(ContextOrigin.OTHER, scopes, pick.data, if (clamped != null) 0 else defaultScopeIndex(scopes))
    }

    val liveText = vf?.let(::readVirtualFileText) ?: reviewSource?.text ?: return null
    val resolvedPath = reviewSource?.path ?: path
    val resolvedAbs = vf?.path ?: effectiveAbs
    data.put(SUMMARY_SOURCE_TEXT, liveText)
    if (reviewSource != null) {
        summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        openOnWall?.let { open ->
            data.put(ContextKeys.OPEN_ON_CODE_WALL) { context ->
                val paths = context.files.toSet()
                val selected = reviewFiles.filter { it !is ReviewFile && it !is PatchSource && it.path in paths }
                if (selected.isNotEmpty()) open(selected, context.label)
            }
        }
    }
    val clamped = clampLineRange(lines, liveText)
    val scopes =
        if (clamped == null) {
            listOf(
                CodeContext(
                    ContextScopeKind.FILE,
                    "File ${resolvedPath.substringAfterLast('/')}",
                    resolvedPath,
                    resolvedAbs,
                    null,
                    SourceSide.CURRENT,
                    capContext(liveText),
                ),
            )
        } else {
            val selection = clamped.takeIf { it.first < it.last }
            val symbols = symbolsForCapturedText(project, resolvedPath, resolvedAbs, liveText, clamped.first)
            sourceScopes(resolvedPath, resolvedAbs, liveText, clamped.first, selection, symbols, null)
        }
    return ContextPick(ContextOrigin.OTHER, scopes, data, if (clamped != null) 0 else defaultScopeIndex(scopes))
}

private fun buildDirectoryContextPick(
    project: Project,
    path: String,
    reviewFiles: List<ReviewSource>,
    summaryTree: ReviewSummaryTree?,
    reviewDestinations: Map<ReviewDestination, () -> Unit>,
    summaryActions: ContextSummaryActions?,
    openOnWall: ((List<ReviewSource>, String) -> Unit)?,
    absolutePath: String?,
): ContextPick? {
    val dir = findDirectoryVirtualFile(project, path, absolutePath)
    val normDirAbs = absolutePath?.let(ReportProjectIndex::normalizeAbsPath)?.trimEnd('/')
    val prefix = if (path.isEmpty()) "" else "$path/"
    val scoped =
        reviewFiles.filter { rf ->
            if (normDirAbs != null && rf.absolutePath.isNotBlank()) {
                val rfAbs = ReportProjectIndex.normalizeAbsPath(rf.absolutePath)
                rfAbs != null && (rfAbs == normDirAbs || rfAbs.startsWith("$normDirAbs/"))
            } else {
                path.isEmpty() || rf.path.startsWith(prefix)
            }
        }
    if (scoped.isEmpty() && dir == null) return null

    val data = ContextData()
    if (reviewDestinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, reviewDestinations)
    dir?.let { data.put(ContextKeys.VIRTUAL_FILE, it) }

    if (scoped.isNotEmpty()) {
        val dirNode = summaryTree?.scopeNode(path, SummaryKind.DIRECTORY)
        if (dirNode != null || summaryTree == null) {
            summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        }
        val isDiff = scoped.all { it is ReviewFile }
        val isCode = scoped.none { it is ReviewFile || it is PatchSource }
        openOnWall?.let { open ->
            when {
                isDiff ->
                    data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context ->
                        val selected = scoped.filter { it.path in context.files.toSet() }
                        if (selected.isNotEmpty()) open(selected, context.label)
                    }
                isCode ->
                    data.put(ContextKeys.OPEN_ON_CODE_WALL) { context ->
                        val selected = scoped.filter { it.path in context.files.toSet() }
                        if (selected.isNotEmpty()) open(selected, context.label)
                    }
            }
        }
        val baseScope = directoryScope(path, scoped)
        val scope = if (baseScope.absolutePath == null && dir != null) baseScope.copy(absolutePath = dir.path) else baseScope
        return ContextPick(ContextOrigin.OTHER, listOf(scope), data)
    }

    val virtualDir = dir ?: return null
    val childrenPreview =
        readSynchronously {
            virtualDir.children.joinToString("\n", limit = 250) { it.name + if (it.isDirectory) "/" else "" }
        }
    val scope =
        CodeContext(
            ContextScopeKind.DIRECTORY,
            "Directory ${path.ifEmpty { "." }}",
            path,
            virtualDir.path,
            null,
            SourceSide.CURRENT,
            capContext(childrenPreview),
            files = emptyList(),
        )
    return ContextPick(ContextOrigin.OTHER, listOf(scope), data)
}

internal fun readVirtualFileText(file: VirtualFile): String? {
    val (readable, cached) =
        readSynchronously {
            readCachedDocumentText(file)
        }
    if (!readable) return null
    val text = cached ?: runCatching { VfsUtilCore.loadText(file) }.getOrNull() ?: return null
    return StringUtil.convertLineSeparators(text)
}

/**
 * Non-blocking suspending variant of [readVirtualFileText] for coroutine callers. At most [maxChars] characters are read,
 * so a huge file is never loaded whole only to be cut afterwards.
 */
internal suspend fun readVirtualFileTextSuspending(
    file: VirtualFile,
    maxChars: Int = Int.MAX_VALUE,
): String? {
    val (readable, cached) = readAction { readCachedDocumentText(file, maxChars) }
    if (!readable) return null
    val text =
        cached ?: withContext(Dispatchers.IO) {
            runCatching {
                // A character takes at least one byte, so a file no longer than the cap in bytes is read whole.
                if (file.length <= maxChars) VfsUtilCore.loadText(file) else VfsUtilCore.loadText(file, maxChars)
            }.getOrNull()
        } ?: return null
    return StringUtil.convertLineSeparators(text)
}

private fun readCachedDocumentText(
    file: VirtualFile,
    maxChars: Int = Int.MAX_VALUE,
): Pair<Boolean, String?> {
    if (!file.isValid || file.isDirectory) return false to null
    val text =
        FileDocumentManager
            .getInstance()
            .getCachedDocument(file)
            ?.immutableCharSequence
            ?: return true to null
    return true to (if (text.length > maxChars) text.subSequence(0, maxChars) else text).toString()
}

private fun findDirectoryVirtualFile(
    project: Project,
    relPath: String,
    absolutePath: String? = null,
): VirtualFile? {
    val denial = ProjectSandbox(project).locationDenials(fresh = true)
    return readSynchronously {
        if (absolutePath != null) {
            codeScopeRoots(project)
                .firstNotNullOfOrNull { it.fileSystem.findFileByPath(absolutePath) }
                ?.takeIf { it.isValid && it.isDirectory && denial(it) == null }
                ?.let { return@readSynchronously it }
        }
        codeScopeRoots(project)
            .firstNotNullOfOrNull { root ->
                if (relPath.isEmpty()) root else root.findFileByRelativePath(relPath)
            }?.takeIf { it.isValid && it.isDirectory && denial(it) == null }
    }
}

private fun clampLineRange(
    lines: IntRange?,
    text: String,
): IntRange? {
    if (lines == null) return null
    val total = countLines(text)
    val first = lines.first.coerceIn(1, total)
    val last = lines.last.coerceIn(first, total)
    return first..last
}

private fun countLines(text: String): Int {
    if (text.isEmpty()) return 1
    var count = text.count { it == '\n' } + 1
    if (text.endsWith('\n')) count = maxOf(1, count - 1)
    return count
}

private fun sliceLines(
    text: String,
    range: IntRange,
): String {
    val split = text.removeSuffix("\n").split('\n')
    val from = (range.first - 1).coerceIn(0, split.size)
    val to = range.last.coerceIn(from, split.size)
    return split.subList(from, to).joinToString("\n")
}
