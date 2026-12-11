package dev.insight.review

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import javax.swing.JComponent

/**
 * What an Explain run explains: the [files] beneath a summary entry, the [lines] of one file's part, the [context] of
 * summaries from the root down to the entry, and the user's [instructions].
 */
internal data class ExplainTarget(
    val label: String,
    val files: List<String>,
    val lines: IntRange? = null,
    val context: List<SummaryLevel> = emptyList(),
    val instructions: String = "",
)

/** One summary on the way from the root to an explained entry: where it sits and what it says. */
internal data class SummaryLevel(
    val label: String,
    val text: String,
)

/** The summary of [node] in [summaries], found by identity: the card may show another version of the tree. */
internal fun ReviewSummaries.textOf(node: SummaryNode): String? = tree.byIdentity(node.identity)?.let { text(it.id) }

/**
 * The summaries from the root down to [node], found by identity, so the model sees the purpose of the whole before the part.
 * Levels without a summary are left out, and so is a level that repeats the one below (a single child's summary reused).
 */
internal fun ReviewSummaries.chainTo(node: SummaryNode): List<SummaryLevel> {
    val entry = tree.byIdentity(node.identity) ?: return emptyList()
    val levels =
        generateSequence(entry) { it.parent?.let(tree::get) }
            .toList()
            .asReversed()
            .mapNotNull { level -> text(level.id)?.let { SummaryLevel(levelLabel(level), it) } }
    return levels.filterIndexed { i, level -> i == levels.lastIndex || level.text != levels[i + 1].text }
}

private fun levelLabel(node: SummaryNode): String =
    when {
        node.kind == SummaryKind.ROOT -> node.label
        node.isTopicBranch && node.kind == SummaryKind.GROUP -> "${node.path} · ${node.label}"
        node.isTopicBranch -> node.path
        else -> node.location
    }

/** The heading of an Explain result: the entry's [location], then the [instructions] on the following lines. */
internal fun explainHeading(
    location: String,
    instructions: String,
): String = ("Explain $location" + if (instructions.isBlank()) "" else "\n" + instructions.trim()).trim()

/** The target of an Explain link: the summary entry [node], with the [instructions] its dialog asked. */
internal fun explainTarget(
    node: SummaryNode,
    summaries: ReviewSummaries,
    instructions: String,
): ExplainTarget = ExplainTarget(node.location, node.files, node.lines, summaries.chainTo(node), instructions)

/** The request of an Explain run on [target]; [diff] chooses the diff or code review tools. */
internal fun explainRequest(
    target: ExplainTarget,
    diff: Boolean,
): String {
    val listed =
        target.files.take(MAX_LISTED_FILES).joinToString("\n") { "- $it" } +
            if (target.files.size > MAX_LISTED_FILES) "\n- … and ${target.files.size - MAX_LISTED_FILES} more" else ""
    val subject = if (diff) "change" else "code"
    val read = if (diff) "read_diff_files (removed lines included)" else "read_code"
    val notes = if (diff) "add_diff_notes" else "add_code_notes"
    val cite = if (diff) "path:line with the side" else "path:line"
    val scope =
        "Explain ${target.label}" + (target.lines?.let { ", lines ${it.first}-${it.last}" } ?: "") +
            " (${target.files.size} file${if (target.files.size == 1) "" else "s"}):\n$listed"
    // The chain of summaries is what grounds Why: without the larger picture, a part's purpose can only be guessed.
    val context =
        if (target.context.isEmpty()) {
            ""
        } else {
            "\n\nContext, from the whole $subject down to this entry. Each summary was " +
                "generated from the $subject beneath it; use them to place this entry in the larger picture, not as proof:\n" +
                target.context.withIndex().joinToString("\n") { (i, level) ->
                    "${i + 1}. ${level.label}${if (i == target.context.lastIndex) " (this entry)" else ""}: ${level.text}"
                }
        }
    val instructions =
        target.instructions
            .takeIf { it.isNotBlank() }
            ?.let {
                "\n\nThe user asks (answer this first and fully; use the structure below only where it helps):\n$it"
            }.orEmpty()
    return scope + context + instructions + "\n\n" +
        """
        Read the evidence with $read before answering. Then answer in three short parts:
        What: what this $subject does, in one to three sentences.
        How: the mechanism in the order it runs, as numbered steps: where control or data enters, the decisions it passes,
        the state it changes, and where results leave. Name the functions and cite $cite.
        Why: ${if (diff) "the problem this change solves and what behaved differently before" else "the problem this code solves"},
        and the design choices that matter. Ground each reason in the context above, the code, comments, tests or names, and
        say which. If the reason is not visible in them, say so instead of guessing.
        Mark the key How steps with $notes, numbered as in your text, with the symbol attached.
        """.trimIndent() + "\n" +
        "Reply in plain text under the headings What, How and Why. Refer to functions by name."
}

internal const val MAX_LISTED_FILES = 40

/** Asks what the explanation should focus on before an Explain run starts. */
internal class ExplainDialog(
    project: Project,
    private val heading: String,
    private val summary: String?,
) : DialogWrapper(project) {
    private val text =
        JBTextArea(6, 60).apply {
            lineWrap = true
            wrapStyleWord = true
            emptyText.text = "Optional: questions or instructions, e.g. why is the cache cleared here, or focus on error handling"
        }
    val instructions: String get() = text.text.trim()

    init {
        title = "Explain"
        setOKButtonText("Explain")
        init()
    }

    override fun createCenterPanel(): JComponent =
        panel {
            row { label(heading).applyToComponent { font = JBFont.label().asBold() } }
            summary?.let { summary ->
                row {
                    cell(
                        JBTextArea(summary).apply {
                            isEditable = false
                            isOpaque = false
                            lineWrap = true
                            wrapStyleWord = true
                            font = JBFont.small()
                            foreground = UIUtil.getContextHelpForeground()
                            columns = 60
                        },
                    ).align(AlignX.FILL)
                }
            }
            row {
                text(
                    "The assistant reads the evidence and explains what it does, how it works and why, in the context of the summaries above it.",
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                )
            }
            row {
                cell(JBScrollPane(text).apply { preferredSize = Dimension(JBUI.scale(520), JBUI.scale(120)) }).align(Align.FILL)
            }.resizableRow()
        }

    override fun getDimensionServiceKey(): String = "Insight.ExplainDialog"

    override fun getPreferredFocusedComponent(): JComponent = text
}

/** The Explain link of a summary entry, disabled while the chat cannot start a turn. */
internal fun explainLink(
    explain: () -> Unit,
    enabled: Boolean,
    font: java.awt.Font,
): ActionLink =
    ActionLink("Explain") { explain() }.apply {
        this.font = font
        isEnabled = enabled
        toolTipText =
            if (enabled) {
                "Ask the chat what this does, how it works and why (/explain)"
            } else {
                "Available when the chat is idle"
            }
    }
