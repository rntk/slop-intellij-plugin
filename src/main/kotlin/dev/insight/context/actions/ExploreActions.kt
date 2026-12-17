package dev.insight.context.actions

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.insight.InsightBundle
import dev.insight.agent.codeScopeRoots
import dev.insight.callgraph.CallGraphAnalyzer
import dev.insight.callgraph.openCallGraph
import dev.insight.canvas.openCanvasSession
import dev.insight.codereview.DeepTopicsTarget
import dev.insight.codereview.ScopedReviewOpener
import dev.insight.codereview.ScopedReviewView
import dev.insight.codereview.codeMatchFocus
import dev.insight.codereview.findCodeScopeFile
import dev.insight.codereview.loadDirectorySnapshot
import dev.insight.codereview.loadFilesSnapshot
import dev.insight.codereview.loadSingleFileSnapshot
import dev.insight.codereview.openCodeHeatmap
import dev.insight.codereview.openCodeMatch
import dev.insight.codereview.openDeepTopics
import dev.insight.codereview.openOnCodeWall
import dev.insight.codereview.showInSummaryTree
import dev.insight.context.ContextAction
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextRequest
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReviewDestination
import dev.insight.context.ScopedReviewDestination
import dev.insight.context.location
import dev.insight.ui.SourceChainLocation
import dev.insight.ui.openSourceChain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The directory or single file on canvas, with non-review hosts able to supply their own opener. */
internal class OpenCanvasSessionContextAction : ContextAction {
    override val id = "explore.canvas"
    override val title get() = InsightBundle.message("context.action.canvas")
    override val group = "Explore"
    override val order = 10

    override fun isAvailable(request: ContextRequest) = canOpenOnCanvas(request.facts())

    override fun perform(request: ContextRequest) {
        if (request.context.kind == ContextScopeKind.DIRECTORY) {
            val directory = request.data[ContextKeys.VIRTUAL_FILE]?.takeIf { it.isValid && it.isDirectory }
            if (directory != null) return openCanvasSession(request.project, directory)
            val path = request.context.absolutePath ?: return
            resolveThenShow(
                request.project,
                InsightBundle.message("context.action.missing.file", request.context.location()),
                resolve = { findCodeScopeFile(request.project, path, directory = true) },
                show = { openCanvasSession(request.project, it) },
            )
            return
        }
        if (ContextKeys.REVIEW_FILE !in request.data) {
            request.data[ContextKeys.OPEN_ON_CANVAS]?.let { return it(request.context) }
        }
        val file =
            request.sourceFile()
                ?: return report(request.project, InsightBundle.message("context.action.missing.file", request.context.location()))
        val line =
            request.context.lines?.first
                ?: request.candidates
                    .firstOrNull { it.kind == ContextScopeKind.SELECTION || it.kind == ContextScopeKind.LINE }
                    ?.lines
                    ?.first
                ?: request.candidates.firstNotNullOfOrNull { it.lines?.first }
        openCanvasSession(request.project, file, line)
    }
}

/** The diff file on canvas together with the other changed files connected to it in the review. */
internal class OpenDiffCanvasSessionContextAction : ContextAction {
    override val id = "explore.canvasRelated"
    override val title get() = InsightBundle.message("context.action.canvas.related")
    override val group = "Explore"
    override val order = 11

    override fun isAvailable(request: ContextRequest) = canOpenDiffRelatedOnCanvas(request.facts())

    override fun perform(request: ContextRequest) {
        request.data[ContextKeys.OPEN_ON_CANVAS]?.invoke(request.context)
    }
}

/** The call graph of the function the context covers. */
internal class ShowCallGraphContextAction : ContextAction {
    override val id = "explore.callGraph"
    override val title get() = InsightBundle.message("context.action.call.graph")
    override val group = "Explore"
    override val order = 20

    override fun isAvailable(request: ContextRequest) = canShowCallGraph(request.facts())

    override fun perform(request: ContextRequest) {
        val context = request.context
        val symbol = context.symbol ?: return
        val lines = context.lines ?: return
        val file =
            request.sourceFile() ?: return report(request.project, InsightBundle.message("context.action.missing.file", context.location()))
        val project = request.project
        resolveThenShow(
            project,
            InsightBundle.message("context.action.missing.symbol", symbol.name, context.path ?: file.name),
            resolve = {
                declarationAt(project, file, lines.first, symbol, CallGraphAnalyzer::findFunction)
                    ?.let { it to CallGraphAnalyzer.describe(project, it, 0, 0).name }
            },
            show = { (function, name) -> openCallGraph(project, function, name) },
        )
    }
}

/** The context's lines of its file in a one-column source chain. */
internal class OpenSideBySideContextAction : ContextAction {
    override val id = "explore.sideBySide"
    override val title get() = InsightBundle.message("context.action.side.by.side")
    override val group = "Explore"
    override val order = 40

    override fun isAvailable(request: ContextRequest) = canOpenSideBySide(request.facts())

    override fun perform(request: ContextRequest) {
        val context = request.context
        val lines = context.lines ?: return
        val file =
            request.sourceFile() ?: return report(request.project, InsightBundle.message("context.action.missing.file", context.location()))
        // Source chain lines are 0-based.
        val first = (lines.first - 1).coerceAtLeast(0)
        val location = SourceChainLocation(context.path ?: file.name, context.label, first, (lines.last - 1).coerceAtLeast(first), file)
        openSourceChain(request.project, listOf(location), "${file.name} · ${context.label}")
    }
}

/** The file in the Code Review summaries, in the Tree view. */
internal class ShowInSummaryTreeContextAction : ContextAction {
    override val id = "explore.summaryTree"
    override val title get() = InsightBundle.message("context.action.summary.tree")
    override val group = "Explore"
    override val order = 50

    override fun isAvailable(request: ContextRequest) = canShowInSummaryTree(request.facts())

    override fun perform(request: ContextRequest) {
        val file =
            request.sourceFile()
                ?: return report(request.project, InsightBundle.message("context.action.missing.file", request.context.location()))
        showInSummaryTree(request.project, file)
    }
}

internal class OpenDiffsWallContextAction : ContextAction {
    override val id = "explore.diffsWall"
    override val title get() = InsightBundle.message("context.action.diffs.wall")
    override val group = "Explore"
    override val order = 12

    override fun isAvailable(request: ContextRequest) =
        request.origin != ContextOrigin.DIFFS_WALL &&
            request.context.kind != ContextScopeKind.SUMMARY &&
            ContextKeys.OPEN_ON_DIFFS_WALL in request.data &&
            request.context.files.isNotEmpty()

    override fun perform(request: ContextRequest) {
        request.data[ContextKeys.OPEN_ON_DIFFS_WALL]?.invoke(request.context)
    }
}

/** A walkthrough scoped to the picked part of a review's diff: what caused it and what it leads to. */
internal class WalkthroughScopeContextAction : ContextAction {
    override val id = "explore.walkthroughScope"
    override val title get() = InsightBundle.message("context.action.walkthrough.scope")
    override val group = "Explore"
    override val order = 14

    override fun isAvailable(request: ContextRequest) =
        ContextKeys.WALK_SCOPE in request.data &&
            request.context.path != null &&
            request.context.kind in WALKABLE_SCOPES

    override fun perform(request: ContextRequest) {
        request.data[ContextKeys.WALK_SCOPE]?.invoke(request.context)
    }

    private companion object {
        val WALKABLE_SCOPES =
            setOf(
                ContextScopeKind.SELECTION,
                ContextScopeKind.LINE,
                ContextScopeKind.SYMBOL,
                ContextScopeKind.HUNK,
                ContextScopeKind.FILE_DIFF,
            )
    }
}

internal class OpenCodeWallContextAction : ContextAction {
    override val id = "explore.codeWall"
    override val title get() = InsightBundle.message("context.action.code.wall")
    override val group = "Explore"
    override val order = 13

    override fun isAvailable(request: ContextRequest) =
        request.origin != ContextOrigin.CODE_WALL &&
            request.context.kind != ContextScopeKind.SUMMARY &&
            ((ContextKeys.OPEN_ON_CODE_WALL in request.data && request.context.files.isNotEmpty()) || canOpenCodeWall(request.facts()))

    override fun perform(request: ContextRequest) {
        request.data[ContextKeys.OPEN_ON_CODE_WALL]?.let { return it(request.context) }
        val file =
            request.sourceFile()
                ?: return report(request.project, InsightBundle.message("context.action.missing.file", request.context.location()))
        openOnCodeWall(request.project, file)
    }
}

/** Opens Topics for the picked directory, file, or non-patch multi-file scope. */
internal class OpenTopicsContextAction : ContextAction {
    override val id = "explore.topics"
    override val title get() = InsightBundle.message("context.action.topics")
    override val group = "Explore"
    override val order = 54

    override fun isAvailable(request: ContextRequest) = canOpenScopedCodeView(request.facts())

    override fun perform(request: ContextRequest) {
        openScopedCodeView(request, ScopedReviewView.TOPICS)
    }
}

/** Opens the Deep topics view for the picked directory, file (or file diff's on-disk file), symbol/class, or multi-file scope. */
internal class OpenDeepTopicsContextAction : CodeTargetContextAction(::openDeepTopics) {
    override val id = "explore.deepTopics"
    override val title get() = InsightBundle.message("context.action.deep.topics")
    override val order = 55

    override fun isAvailable(request: ContextRequest) = canOpenDeepTopics(request.facts())

    override fun perform(request: ContextRequest) {
        if (request.context.kind == ContextScopeKind.CHANGE) {
            openScopedCodeView(request, ScopedReviewView.DEEP_TOPICS)
        } else {
            super.perform(request)
        }
    }
}

/** Opens the experimental Code heatmap for the picked directory, file, or symbol/class. */
internal class OpenCodeHeatmapContextAction : CodeTargetContextAction(::openCodeHeatmap) {
    override val id = "explore.codeHeatmap"
    override val title get() = InsightBundle.message("context.action.code.heatmap")
    override val order = 56
}

/**
 * Opens Code match over the whole project, scrolled to the picked directory, file, symbol, line, selection, or hunk; the code of
 * a picked symbol, line, selection, or hunk becomes the reference. Hidden where the review's own Code match covers the context.
 */
internal class OpenCodeMatchContextAction : ContextAction {
    override val id = "explore.codeMatch"
    override val title get() = InsightBundle.message("context.action.code.match")
    override val group = "Explore"
    override val order = 56

    override fun isAvailable(request: ContextRequest) =
        canOpenCodeMatch(request.facts()) && request.reviewCodeMatch()?.covers(request.context) != true

    override fun perform(request: ContextRequest) {
        val context = request.context
        val project = request.project
        val root =
            codeScopeRoots(project).firstOrNull()
                ?: return report(project, InsightBundle.message("context.action.missing.file", context.location()))
        // The picked code is only the reference and scroll target; the search covers the whole project.
        val file = if (context.kind == ContextScopeKind.DIRECTORY) null else request.sourceFile()
        val focus = codeMatchFocus(file?.let { context.copy(path = context.path ?: it.name, absolutePath = it.path) } ?: context)
        openCodeMatch(project, DeepTopicsTarget.Directory("", root.path, project.name), focus)
    }
}

/** The review's Code match when the host's review has one: whole, or scrolled to a picked context it covers. */
internal fun ContextRequest.reviewCodeMatch() =
    data[ContextKeys.REVIEW_DESTINATIONS]?.get(ReviewDestination.CODE_MATCH) as? ScopedReviewDestination

/** Opens Atoms for the picked directory, file, or non-patch multi-file scope when no scoped review destination covers it. */
internal class OpenAtomsContextAction : ContextAction {
    override val id = "explore.atoms"
    override val title get() = InsightBundle.message("context.action.atoms")
    override val group = "Explore"
    override val order = 57

    override fun isAvailable(request: ContextRequest): Boolean {
        if (!canOpenScopedCodeView(request.facts())) return false
        val scoped = request.data[ContextKeys.REVIEW_DESTINATIONS]?.get(ReviewDestination.ATOMS) as? ScopedReviewDestination
        return scoped?.covers(request.context) != true
    }

    override fun perform(request: ContextRequest) {
        openScopedCodeView(request, ScopedReviewView.ATOMS)
    }
}

/** Opens Constructs (error handling & syntax constructs) for the picked directory, file, or non-patch multi-file scope. */
internal class OpenErrorHandlingContextAction : ContextAction {
    override val id = "explore.errorHandling"
    override val title get() = InsightBundle.message("context.action.error.handling")
    override val group = "Explore"
    override val order = 58

    override fun isAvailable(request: ContextRequest) = canOpenScopedCodeView(request.facts())

    override fun perform(request: ContextRequest) {
        openScopedCodeView(request, ScopedReviewView.ERROR_HANDLING)
    }
}

private fun openScopedCodeView(
    request: ContextRequest,
    view: ScopedReviewView,
) {
    val context = request.context
    val project = request.project
    val opener = project.service<ScopedReviewOpener>()
    when (context.kind) {
        ContextScopeKind.DIRECTORY -> {
            val path = context.path.orEmpty()
            val title = path.substringAfterLast('/').ifEmpty { project.name }
            val directory = request.data[ContextKeys.VIRTUAL_FILE]?.takeIf { it.isValid && it.isDirectory }
            if (directory != null) {
                opener.open(title, view) { loadDirectorySnapshot(project, directory) }
                return
            }
            val absolutePath = context.absolutePath ?: return
            opener.open(title, view) {
                val dir = readAction { findCodeScopeFile(project, absolutePath, directory = true) }
                if (dir == null) {
                    withContext(
                        Dispatchers.EDT,
                    ) { report(project, InsightBundle.message("context.action.missing.file", context.location())) }
                    null
                } else {
                    loadDirectorySnapshot(project, dir)
                }
            }
        }
        ContextScopeKind.FILE -> {
            val file =
                request.sourceFile()
                    ?: return report(project, InsightBundle.message("context.action.missing.file", context.location()))
            val title = context.path?.substringAfterLast('/') ?: file.name
            opener.open(title, view) { loadSingleFileSnapshot(project, file) }
        }
        ContextScopeKind.CHANGE -> {
            val absolutePaths =
                request.data[ContextKeys.LINKED_FILES]
                    .orEmpty()
                    .mapNotNull { linked -> linked.absolutePath?.let { linked.path to it } }
                    .toMap()
            opener.open(context.label, view) {
                loadFilesSnapshot(project, context.files, label = context.label, absolutePaths = absolutePaths)
            }
        }
        else -> {}
    }
}

/** Opens a view scoped like Deep topics for the picked directory, file, or symbol/class. */
internal abstract class CodeTargetContextAction(
    private val open: (Project, DeepTopicsTarget) -> Unit,
) : ContextAction {
    override val group = "Explore"

    override fun isAvailable(request: ContextRequest) = canOpenCodeTarget(request.facts())

    override fun perform(request: ContextRequest) {
        val context = request.context
        val project = request.project
        when (context.kind) {
            ContextScopeKind.DIRECTORY -> {
                val path = context.path.orEmpty()
                val label = path.substringAfterLast('/').ifEmpty { project.name }
                val directory = request.data[ContextKeys.VIRTUAL_FILE]?.takeIf { it.isValid && it.isDirectory }
                if (directory != null) {
                    open(project, DeepTopicsTarget.Directory(path, directory.path, label))
                    return
                }
                val absolutePath = context.absolutePath ?: return
                resolveThenShow(
                    project,
                    InsightBundle.message("context.action.missing.file", context.location()),
                    resolve = { findCodeScopeFile(project, absolutePath, directory = true) },
                    show = { dir -> open(project, DeepTopicsTarget.Directory(path, dir.path, label)) },
                )
            }
            ContextScopeKind.FILE, ContextScopeKind.FILE_DIFF -> {
                val file =
                    request.sourceFile()
                        ?: return report(project, InsightBundle.message("context.action.missing.file", context.location()))
                val path = context.path ?: file.name
                open(project, DeepTopicsTarget.File(path, file.path, path.substringAfterLast('/')))
            }
            ContextScopeKind.SYMBOL -> {
                val file =
                    request.sourceFile()
                        ?: return report(project, InsightBundle.message("context.action.missing.file", context.location()))
                val lines = context.lines ?: return
                val symbol = context.symbol ?: return
                val path = context.path ?: file.name
                val displayName = "${symbol.qualifiedName ?: symbol.name} (${path.substringAfterLast('/')})"
                open(
                    project,
                    DeepTopicsTarget.Symbol(path, file.path, symbol.name, symbol.qualifiedName, lines, displayName),
                )
            }
            else -> {}
        }
    }
}
