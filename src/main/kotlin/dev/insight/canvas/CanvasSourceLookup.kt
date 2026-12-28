package dev.insight.canvas

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.awt.RelativePoint
import dev.insight.InsightBundle
import dev.insight.agent.ProjectSandbox
import dev.insight.graph.CallGraphNode
import dev.insight.ui.labelListCellRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.awt.event.MouseEvent

/**
 * Looks up what the reader points at in a card's code, a link or a selection, and opens what they choose of it with
 * [opener]. Matches of a selection are offered only while the canvas is [ready], in a popup that closes with [parent].
 * EDT.
 */
internal class CanvasSourceLookup(
    private val project: Project,
    private val scope: CoroutineScope,
    private val controller: CanvasSessionController,
    private val opener: CanvasCardOpener,
    private val parent: Disposable,
    private val ready: () -> Boolean,
    private val onStatus: (String) -> Unit,
) {
    private val model = controller.model
    private var selectionSearch: Job? = null

    /** Follows [link]: a use opens the card of what it names; a symbol's own declared name lists its callers and users. */
    fun openLink(
        pane: CanvasSourcePane,
        link: CanvasLink,
        event: MouseEvent,
    ) {
        if (link.definition) return findLinkUsages(pane, link, event)
        val targets = link.targets.mapNotNull(controller::node)
        when {
            targets.isEmpty() -> onStatus("This link leads nowhere the graph knows.")
            targets.size == 1 -> opener.openSymbol(pane.owner, link, targets.single().id)
            else ->
                JBPopupFactory
                    .getInstance()
                    .createPopupChooserBuilder(targets)
                    .setTitle("Open Card")
                    .setRenderer(labelListCellRenderer { node: CallGraphNode -> canvasTargetLabel(node, controller::relative) })
                    .setItemChosenCallback { node -> opener.openSymbol(pane.owner, link, node.id) }
                    .createPopup()
                    .show(RelativePoint(event))
        }
    }

    /**
     * Searches the project for [text], selected in card [cardId], and offers to open a match; a new search replaces the
     * one under way. Matches on [lines] of [source], where [range] of it is selected, are left out.
     */
    fun searchSelection(
        cardId: String,
        text: String,
        at: RelativePoint,
        source: CanvasSource? = null,
        range: IntRange? = null,
        lines: IntRange? = null,
    ) {
        selectionSearch?.cancel()
        selectionSearch =
            scope.launch(Dispatchers.EDT) {
                try {
                    val sandbox = ProjectSandbox(project)
                    val matches =
                        withBackgroundProgress(project, InsightBundle.message("canvas.selection.search.progress")) {
                            findCanvasSelectionMatches(sandbox, text, source?.file, lines)
                        }
                    if (!ready() || model.card(cardId) == null || !at.component.isShowing) return@launch
                    if (matches.isEmpty()) {
                        onStatus(InsightBundle.message("canvas.selection.search.empty"))
                        return@launch
                    }
                    onStatus("")
                    val popup =
                        JBPopupFactory
                            .getInstance()
                            .createPopupChooserBuilder(matches)
                            .setTitle(InsightBundle.message("canvas.selection.search.title"))
                            .setNamerForFiltering { it.path }
                            .setRenderer(
                                labelListCellRenderer { match: CanvasSearchMatch ->
                                    match.line?.let { "${match.path}:${it + 1}  ·  ${match.preview}" } ?: match.path
                                },
                            ).setItemChosenCallback { match ->
                                if (!ready() || model.card(cardId) == null) return@setItemChosenCallback
                                if (!match.file.isValid) {
                                    onStatus(InsightBundle.message("canvas.selection.search.missing", match.path))
                                    return@setItemChosenCallback
                                }
                                opener.openSearchMatch(cardId, match, text, source, range)
                            }.createPopup()
                    Disposer.register(parent, popup)
                    popup.show(at)
                } catch (e: Exception) {
                    if (e is CancellationException || e is ControlFlowException) throw e
                    LOG.warn("Unable to search for canvas selection", e)
                    onStatus(InsightBundle.message("canvas.selection.search.failed"))
                }
            }
    }

    /** Searches the usages of what [link] names, and offers to open the files they are in. */
    fun findLinkUsages(
        pane: CanvasSourcePane,
        link: CanvasLink,
        event: MouseEvent,
    ) {
        val targets = link.targets.filter(controller::canFindUsages).mapNotNull(controller::node)
        when {
            targets.isEmpty() -> onStatus("Cannot search usages for this symbol.")
            targets.size == 1 -> searchLinkUsages(pane, link, targets.single().id, event)
            else ->
                JBPopupFactory
                    .getInstance()
                    .createPopupChooserBuilder(targets)
                    .setTitle("Find Usages Of")
                    .setRenderer(labelListCellRenderer { node: CallGraphNode -> canvasTargetLabel(node, controller::relative) })
                    .setItemChosenCallback { node -> searchLinkUsages(pane, link, node.id, event) }
                    .createPopup()
                    .show(RelativePoint(event))
        }
    }

    private fun searchLinkUsages(
        pane: CanvasSourcePane,
        link: CanvasLink,
        target: Int,
        event: MouseEvent,
    ): Job =
        scope.launch(Dispatchers.EDT) {
            val name = controller.node(target)?.name ?: "symbol"
            reportingFailure(LOG, "Unable to find usages of $name", { reason -> onStatus("Could not find usages of $name: $reason") }) {
                val found = controller.findUsages(target)
                onStatus(if (found.usages.isEmpty()) "No project usages found for $name." else "")
                if (found.usages.isEmpty()) return@launch
                val files = canvasUsageFiles(found.usages)
                val choices =
                    listOfNotNull(usagesOpenAllText(files)?.let { UsageChoice.All(it) }) + files.map { UsageChoice.File(it) }
                JBPopupFactory
                    .getInstance()
                    .createPopupChooserBuilder(choices)
                    .setTitle("Usages of ${found.targetName}")
                    .setRenderer(
                        labelListCellRenderer { choice: UsageChoice ->
                            when (choice) {
                                is UsageChoice.All -> choice.label
                                is UsageChoice.File -> choice.file.let { "${it.fileName} (${it.usages.size}) · ${usageFileDetail(it)}" }
                            }
                        },
                    ).setItemChosenCallback { choice ->
                        when (choice) {
                            is UsageChoice.All -> opener.openUsageFiles(pane.owner, link.range, files, found.targetName)
                            is UsageChoice.File -> opener.openUsageFiles(pane.owner, link.range, listOf(choice.file), found.targetName)
                        }
                    }.createPopup()
                    .show(RelativePoint(event))
            }
        }

    /** A row of the usages popup: one file, or every file at once. */
    private sealed interface UsageChoice {
        data class All(
            val label: String,
        ) : UsageChoice

        data class File(
            val file: CanvasUsageFile,
        ) : UsageChoice
    }

    private companion object {
        val LOG = logger<CanvasSourceLookup>()
    }
}
