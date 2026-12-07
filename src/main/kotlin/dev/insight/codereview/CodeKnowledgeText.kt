package dev.insight.codereview

import dev.insight.knowledge.RenderedDoc
import dev.insight.knowledge.ui.KnowledgeReport
import dev.insight.knowledge.ui.ReportKind
import dev.insight.knowledge.ui.fenced

/*
 * The wording and bookkeeping of the Knowledge view of a code review, apart from the IDE: status lines, the docs label, the
 * Markdown of a rendered draft and its diff, how new reports replace old ones, and the activity log. CodeKnowledge calls these.
 */

/** The most activity lines kept for the page. */
internal const val MAX_ACTIVITY = 400

internal const val NO_DOCS_STATUS = "No docs to check. Add Markdown files under flows/ or choose docs."
internal const val NO_SCOPE_STATUS = "There are no files in scope to distill."

private const val DEFAULT_DOCS = "flows/*.md"

/** "1 doc" or "3 docs". */
private fun docCount(n: Int): String = "$n ${if (n == 1) "doc" else "docs"}"

/** What "Check docs" reads: the flows folder, or the number of chosen docs. */
internal fun docsLabel(chosen: Int): String = if (chosen == 0) DEFAULT_DOCS else "$chosen chosen ${if (chosen == 1) "doc" else "docs"}"

/** How a drift check ended: [claims] statements in [docs] docs, [issues] of them to look at and [ok] fine. */
internal fun checkStatus(
    claims: Int,
    docs: Int,
    issues: Int,
    ok: Int,
): String = "Checked $claims statements in ${docCount(docs)}: $issues to look at, $ok ok."

/** The status when distilling cannot start for want of a model. */
internal fun noAssistantStatus(reason: String?): String =
    "No assistant is configured ($reason). Set up a model in Settings, then distill the scope."

/** How a distillation ended. */
internal fun distillStatus(
    distilled: Int,
    partitions: Int,
    skipped: Int,
    submitted: Int,
    rejected: Int,
): String = "Distilled $distilled of $partitions areas ($skipped unchanged): $submitted ops, $rejected rejected by the ratchet."

/** How rendering a draft of [path] from [claims] claims ended. */
internal fun renderStatus(
    path: String,
    claims: Int,
): String = "Rendered a draft of $path from $claims claims; nothing was written."

/** [existing] reports with those of the kinds [fresh] brings replaced by [fresh], in the order of [ReportKind]. */
internal fun mergeReports(
    existing: List<KnowledgeReport>,
    fresh: List<KnowledgeReport>,
): List<KnowledgeReport> {
    val kinds = fresh.mapTo(mutableSetOf()) { it.kind }
    return (existing.filter { it.kind !in kinds } + fresh).sortedBy { it.kind.ordinal }
}

/** The last [max] lines recorded; safe to use from any thread. */
internal class ActivityLog(
    private val max: Int = MAX_ACTIVITY,
) {
    private val lines = ArrayDeque<String>()

    fun add(line: String) {
        synchronized(lines) {
            if (lines.size >= max) lines.removeFirst()
            lines.addLast(line)
        }
    }

    fun clear() = synchronized(lines) { lines.clear() }

    /** The lines, oldest first. */
    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }
}

/** The draft of [doc] as shown on the page: a note, the text, what was left out and why, and warnings. */
internal fun draftMarkdown(
    doc: RenderedDoc,
    exists: Boolean,
): String =
    buildString {
        appendLine(
            "> Draft for `${doc.path}`${if (exists) "" else " (a new doc)"}. Nothing was written to disk; use Copy draft to take it.",
        )
        appendLine()
        append(doc.markdown.trimEnd())
        appendLine()
        if (doc.excluded.isNotEmpty()) {
            val counts =
                doc.excluded
                    .groupingBy { it.reason }
                    .eachCount()
                    .entries
                    .joinToString(", ") { (reason, n) -> "$n ${reason.name.lowercase().replace('_', ' ')}" }
            appendLine()
            appendLine("---")
            appendLine()
            appendLine("Left out of the draft: $counts.")
        }
        if (doc.warnings.isNotEmpty()) {
            appendLine()
            appendLine("Warnings:")
            doc.warnings.forEach { appendLine("- $it") }
        }
    }

/** The page's diff of the draft for [path] against the existing doc; [diff] is blank when they match. */
internal fun diffMarkdown(
    path: String,
    diff: String,
    exists: Boolean,
): String =
    buildString {
        appendLine("# Diff for $path")
        appendLine()
        if (diff.isBlank()) {
            appendLine("The draft matches the existing doc.")
            return@buildString
        }
        appendLine(
            if (exists) {
                "What the draft would change in the existing doc. A proposal: the doc is not written."
            } else {
                "The doc does not exist yet; this is what the draft would add. A proposal: nothing is written."
            },
        )
        appendLine()
        append(fenced(diff, "diff"))
    }
