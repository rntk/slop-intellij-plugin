package dev.insight.canvas

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.InsightBundle
import dev.insight.linkedtext.LinkedTextNavigator
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** The canvas as [CanvasCardOpener] shows cards on it. EDT. */
internal interface CanvasCardStage {
    /** Whether the canvas is gone, so there is nothing left to show a card on. */
    val closed: Boolean

    /** The card emphasised at the moment, if any. */
    val revealed: String?

    /** Whether card [cardId] has its view. */
    fun mounted(cardId: String): Boolean

    /** Gives card [cardId] and the cards it hangs from their views; false when it is gone. */
    suspend fun ensureLoaded(cardId: String): Boolean

    /** Lays the canvas out, so that cards opened just now have their places. */
    fun layOut()

    /** Emphasises card [cardId] for a moment and focuses it; with [glide], also scrolls it into view. */
    fun reveal(
        cardId: String,
        glide: Boolean = true,
    )

    /** Scrolls card [cardId]'s source to 0-based [line] and brings it into view. */
    fun revealLine(
        cardId: String,
        line: Int,
    )

    /** Scrolls card [cardId]'s source to 0-based [line], leaving the canvas where it is. */
    fun scrollSource(
        cardId: String,
        line: Int,
    )

    fun status(text: String)
}

/**
 * Opens cards for the reader, from links, usages, searches, text references and attached files, and then shows them on
 * [stage]. Code a card already shows is shown there rather than on a new card. EDT.
 */
internal class CanvasCardOpener(
    private val scope: CoroutineScope,
    private val controller: CanvasSessionController,
    private val stage: CanvasCardStage,
) {
    private val model = controller.model

    /** Shows card [cardId], which is open but may not have its view yet. */
    fun show(cardId: String) {
        if (stage.mounted(cardId)) {
            stage.layOut()
            stage.reveal(cardId)
        } else {
            scope.launch(Dispatchers.EDT) {
                if (stage.ensureLoaded(cardId) && !stage.closed) {
                    stage.layOut()
                    stage.reveal(cardId)
                }
            }
        }
    }

    /** Opens the card of [target] from [link] in [parentId]'s source, then shows it. */
    fun openSymbol(
        parentId: String,
        link: CanvasLink,
        target: Int,
    ): Job =
        scope.launch(Dispatchers.EDT) {
            val name = controller.node(target)?.name ?: "symbol"
            stage.status("Opening $name…")
            reportingFailure(LOG, "Unable to open canvas card of $name", { reason -> stage.status("Could not open $name: $reason") }) {
                val card = controller.openSymbol(parentId, link.range.first, link.range.last + 1, target)
                if (!stage.mounted(card.id)) stage.ensureLoaded(card.id)
                stage.status("")
                stage.layOut()
                stage.reveal(card.id)
            }
        }

    /**
     * Opens a card of each whole file of [files] of usages of [targetName] from [range] of [parentId]'s source, one after
     * another, and lists its usage sites on it; then reveals the first card at its first site. A file that cannot be
     * opened is reported and skipped.
     */
    fun openUsageFiles(
        parentId: String,
        range: IntRange,
        files: List<CanvasUsageFile>,
        targetName: String,
    ): Job =
        scope.launch(Dispatchers.EDT) {
            val start = range.first
            val end = maxOf(range.first, range.last + 1)
            val opened = mutableListOf<Pair<String, CardUsages>>()
            val failures = mutableListOf<String>()
            for (file in files) {
                val name = file.fileName
                val progress = if (files.size > 1) " (${opened.size + failures.size + 1}/${files.size})" else ""
                stage.status("Opening $name$progress…")
                reportingFailure(LOG, "Unable to open canvas usage $name", { reason -> failures += "$name: $reason" }) {
                    val found = controller.findFileSuspending(file.filePath) ?: error("Cannot find ${file.path}.")
                    val card = controller.openFile(parentId, start, end, found)
                    val sites = file.sites(targetName)
                    model.setUsages(card.id, sites)
                    if (!stage.mounted(card.id)) stage.ensureLoaded(card.id)
                    opened += card.id to sites
                }
            }
            stage.status(if (failures.isEmpty()) "" else "Could not open ${failures.joinToString("; ")}")
            if (opened.isEmpty()) return@launch
            stage.layOut()
            opened.drop(1).forEach { (id, sites) ->
                sites.sites.firstOrNull()?.let { site -> stage.scrollSource(id, site.line) }
            }
            val (firstId, firstSites) = opened.first()
            stage.reveal(firstId)
            firstSites.sites.firstOrNull()?.let { stage.revealLine(firstId, it.line) }
        }

    /** Opens a card of each of [files], attached to card [cardId], showing each in turn. */
    fun attachFiles(
        cardId: String,
        files: List<VirtualFile>,
    ): Job =
        scope.launch(Dispatchers.EDT) {
            for (attachment in files) {
                reportingFailure(
                    LOG,
                    "Could not attach ${attachment.path}",
                    { reason -> stage.status("Could not attach ${attachment.name}: $reason") },
                ) {
                    val card = controller.openOrAttachFile(cardId, 0, 0, attachment)
                    if (!stage.mounted(card.id)) stage.ensureLoaded(card.id)
                    stage.layOut()
                    stage.reveal(card.id)
                    stage.status("")
                }
            }
        }

    /** Shows [match] of a search for [text], which card [cardId] showed at [range] of [source] when it was searched for. */
    fun openSearchMatch(
        cardId: String,
        match: CanvasSearchMatch,
        text: String,
        source: CanvasSource?,
        range: IntRange?,
    ) = showTextTarget(cardId, canvasPath(match.file.path), match.line, match.path, match.column) { parentId ->
        check(match.file.isValid) { InsightBundle.message("canvas.selection.search.missing", match.path) }
        val (start, end) =
            if (range != null && controller.source(parentId) === source) {
                range.first to range.last + 1
            } else {
                textAnchor(parentId, text.trim())
            }
        controller.openOrAttachFile(parentId, start, end, match.file)
    }

    /**
     * Links in a card's summary and chats keep the reader on the canvas: code the card itself shows scrolls it there,
     * code another card shows reveals that card, and other code opens on a new card from this one (a declaration's
     * symbol card, or the whole file at the referenced line, attached when the graph cannot read it).
     */
    fun textNavigator(cardId: String): LinkedTextNavigator =
        object : LinkedTextNavigator {
            override fun contextFiles(): List<String> =
                model.session
                    .chain(cardId)
                    .asReversed()
                    .filterNot { it.isDirectoryRoot }
                    .map { canvasPath(it.filePath) }
                    .distinct()

            override fun shown(candidates: List<SymbolCandidate>): SymbolCandidate? {
                val spans = shownSpans()
                return candidates
                    .mapNotNull { candidate ->
                        val move =
                            canvasTextMove(
                                cardId,
                                canvasPath(candidate.absolutePath),
                                candidate.line - 1,
                                spans,
                                nearness(cardId),
                                column = candidate.column - 1,
                            )
                        (move as? CanvasTextMove.Scroll)?.let { candidate to nearness(cardId)(it.cardId) }
                    }.minByOrNull { it.second }
                    ?.first
            }

            override fun openFile(
                path: String,
                absolutePath: String?,
                lines: IntRange?,
                column: Int?,
            ) {
                val file = controller.findFile(absolutePath ?: path) ?: return stage.status("Cannot find $path.")
                if (file.isDirectory) return
                showTextTarget(cardId, canvasPath(file.path), lines?.first?.minus(1)?.coerceAtLeast(0), file.name) { parentId ->
                    val (start, end) = textAnchor(parentId, file.name)
                    controller.openOrAttachFile(parentId, start, end, file)
                }
            }

            override fun openDeclaration(
                declaration: SymbolCandidate,
                mention: SymbolMention,
            ) {
                val file = controller.findFile(declaration.absolutePath) ?: return stage.status("Cannot find ${declaration.path}.")
                val line = (declaration.line - 1).coerceAtLeast(0)
                showTextTarget(cardId, canvasPath(file.path), line, mention.name, column = declaration.column - 1) { parentId ->
                    val (start, end) = textAnchor(parentId, mention.name)
                    val node =
                        controller
                            .declarations(file, mention.name)
                            .mapNotNull { node -> nodeLine(node)?.let { node to abs(it - line) } }
                            .filter { it.second <= DECLARATION_LINE_SLACK }
                            .minByOrNull { it.second }
                            ?.first
                    if (node != null) {
                        controller.openSymbol(parentId, start, end, node.id)
                    } else {
                        controller.openOrAttachFile(parentId, start, end, file)
                    }
                }
            }
        }

    private fun canvasPath(path: String): String = controller.relative(path) ?: path

    private fun nearness(contextId: String): (String) -> Int = { canvasCardNearness(model.session, contextId, it) }

    private fun shownSpans(): List<CanvasShownSpan> = canvasShownSpans(model.session, controller::source, ::canvasPath)

    /** Where a card opened from a link in [parentId]'s text anchors: where its source names [name], else its own name. */
    private fun textAnchor(
        parentId: String,
        name: String,
    ): Pair<Int, Int> {
        val range = controller.source(parentId)?.text?.let { canvasTextAnchor(it, name) } ?: controller.usageAnchor(parentId)
        return range.first to maxOf(range.first, range.last + 1)
    }

    /**
     * Shows [path] at 0-based [line] (the file as a whole when null) for a link in [contextId]'s text: scrolls the card
     * that already shows it, nearest [contextId] first, or opens a card from [contextId] with [open] and scrolls a
     * whole-file card to [line]. A [column] on that line must be shown too, for selections that start or end within it.
     */
    private fun showTextTarget(
        contextId: String,
        path: String,
        line: Int?,
        label: String,
        column: Int? = null,
        open: suspend (String) -> CanvasCard,
    ) {
        scope.launch(Dispatchers.EDT) {
            reportingFailure(LOG, "Unable to show $label on the canvas", { reason -> stage.status("Could not open $label: $reason") }) {
                when (val move = canvasTextMove(contextId, path, line, shownSpans(), nearness(contextId), column)) {
                    is CanvasTextMove.Scroll -> showCardLine(move.cardId, move.line)
                    CanvasTextMove.Open -> {
                        stage.status("Opening $label…")
                        if (!stage.ensureLoaded(contextId)) return@launch
                        val card = open(contextId)
                        stage.status("")
                        val scrolls = card.wholeFile || card.kind == CardKind.ATTACHMENT
                        showCardLine(card.id, line.takeIf { scrolls })
                    }
                }
            }
        }
    }

    /** Brings card [cardId] into view, scrolled to 0-based [line] when given. */
    private suspend fun showCardLine(
        cardId: String,
        line: Int?,
    ) {
        if (!stage.ensureLoaded(cardId) || stage.closed) return
        stage.layOut()
        if (line == null) {
            stage.reveal(cardId)
        } else {
            if (stage.revealed != cardId) stage.reveal(cardId, glide = false)
            stage.revealLine(cardId, line)
        }
    }

    private companion object {
        /** How far the line a declaration's name is on may be from where the graph places the declaration. */
        const val DECLARATION_LINE_SLACK = 5
        val LOG = logger<CanvasCardOpener>()
    }
}
