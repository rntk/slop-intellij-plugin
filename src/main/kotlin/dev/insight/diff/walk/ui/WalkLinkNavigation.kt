package dev.insight.diff.walk.ui

import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.walkLinkFile
import dev.insight.diff.walk.walkLinkHunk
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.formatLinkLocation
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolHints
import dev.insight.links.SymbolMention
import dev.insight.model.ReviewFile
import dev.insight.review.wall.WALL_MENU_KEY

/**
 * Where links in text about the walkthrough lead: to the diff's hunk cards on the canvas's current board, which [openHunk] shows and adds when
 * needed, and to [openFile] for anything no hunk shows.
 */
internal class WalkLinkNavigation(
    private val currentBoard: () -> WalkBoard,
    private val walkthrough: () -> Walkthrough,
    private val files: () -> List<ReviewFile>,
    /** Every path of the diff, previous ones included. */
    private val reviewPaths: () -> List<String>,
    private val openHunk: (hunkId: String) -> Unit,
    private val openFile: (path: String, absolutePath: String?, lines: IntRange?, column: Int?) -> Unit,
) {
    private val board: WalkBoard get() = currentBoard()

    /** The paths of the hunk cards on the canvas, in board order. */
    private fun canvasPaths(): List<String> =
        board.cards.mapNotNull { card -> if (card.kind == WalkCard.Kind.HUNK) walkthrough().hunk(card.ref)?.path else null }.distinct()

    /** The hunk a link to [path] at [lines] leads to, preferring cards already on the canvas; null outside the diff's hunks. */
    private fun linkHunk(
        path: String,
        absolutePath: String?,
        lines: IntRange?,
    ): WalkHunk? =
        walkLinkHunk(
            walkthrough(),
            files(),
            path,
            absolutePath,
            lines,
            preferred = board.cards.filter { it.kind == WalkCard.Kind.HUNK }.mapTo(HashSet()) { it.ref },
        )

    /**
     * Follows a link to [path] at [lines] on the canvas: reveals the hunk card spanning them, opening it below the others when
     * it is not on the canvas yet, or opens the editor when no hunk of the diff shows those lines.
     */
    private fun followLink(
        path: String,
        absolutePath: String?,
        lines: IntRange?,
        column: Int?,
    ) {
        val hunk = linkHunk(path, absolutePath, lines)
        if (hunk != null) {
            openHunk(hunk.id)
            return
        }
        openFile(path, absolutePath, lines, column)
    }

    /**
     * Where links in text about the canvas lead, such as its chats: to the diff's hunk cards, opening them on the canvas when
     * needed, and to the editor for anything no hunk shows. [sourceHunk] is the card the text is about, if any.
     */
    fun textNavigator(sourceHunk: String?): ContextualLinkedTextNavigator =
        object : ContextualLinkedTextNavigator {
            private fun sourcePath(): String? = sourceHunk?.let { walkthrough().hunk(it) }?.path

            /** How relevant [path] is: the source card's file, files on the canvas, other changed files, then the rest. */
            private fun tier(path: String): Int {
                val file = walkLinkFile(files(), path, null)?.path
                return when {
                    file == null -> 3
                    file == sourcePath() -> 0
                    file in canvasPaths() -> 1
                    else -> 2
                }
            }

            override fun defaultFile(): String? = sourcePath()

            override fun extraFiles(): List<String> = reviewPaths()

            override fun contextFiles(): List<String> = (listOfNotNull(sourcePath()) + canvasPaths()).distinct()

            override fun rankFiles(candidates: List<String>): List<String> = candidates.sortedBy(::tier)

            override fun preferredFile(candidates: List<String>): String? {
                val best = rankFiles(candidates).firstOrNull() ?: return null
                val bestTier = tier(best)
                return best.takeIf { bestTier < 3 && candidates.count { tier(it) == bestTier } == 1 }
            }

            override fun shown(candidates: List<SymbolCandidate>): SymbolCandidate? =
                candidates.firstOrNull { c ->
                    linkHunk(c.path, c.absolutePath, c.line..c.line)?.id?.let(board::card) != null
                }

            override fun shown(
                candidates: List<SymbolCandidate>,
                hints: SymbolHints,
            ): SymbolCandidate? = shown(candidates)

            override fun linkTooltip(link: ReportLink): String? {
                val editor = "${WALL_MENU_KEY}Click for editor · Right-click for Context…"
                return when (link.kind) {
                    ReportTargetKind.SYMBOL -> {
                        val name = link.symbol?.let { (it.qualifier + it.name).joinToString(".") } ?: link.displayText
                        "Symbol: $name · Click to show its change or declaration · $editor"
                    }
                    ReportTargetKind.FILE -> {
                        val path = (if (link.isAmbiguous) preferredFile(link.candidates) else link.primaryPath) ?: return null
                        val hunk = linkHunk(path, null, link.lines)
                        val action =
                            when {
                                hunk == null -> "Click to open"
                                board.card(hunk.id) != null -> "on canvas · Click to show"
                                else -> "in diff · Click to add card"
                            }
                        "${formatLinkLocation(path, link.lines, link.column)} · $action · $editor"
                    }
                    else -> null
                }
            }

            override fun openFile(
                path: String,
                absolutePath: String?,
                lines: IntRange?,
                column: Int?,
            ) = followLink(path, absolutePath, lines, column)

            override fun openDeclaration(
                declaration: SymbolCandidate,
                mention: SymbolMention,
            ) = followLink(declaration.path, declaration.absolutePath, declaration.line..declaration.line, declaration.column)
        }
}
