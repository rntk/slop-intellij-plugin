package dev.insight.diff

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class ComparisonCommit(
    val hash: String,
    val shortHash: String,
    val subject: String,
    val body: String = "",
    val author: String = "",
    val timestampSeconds: Long = 0L,
)

data class ComparisonCommits(
    val included: List<ComparisonCommit> = emptyList(),
    val includedTruncated: Boolean = false,
    val reversed: List<ComparisonCommit> = emptyList(),
    val reversedTruncated: Boolean = false,
    val error: String? = null,
) {
    val isUnavailable: Boolean get() = error != null
    val isEmpty: Boolean get() = error == null && included.isEmpty() && reversed.isEmpty()
    val isReversedOnly: Boolean get() = error == null && included.isEmpty() && reversed.isNotEmpty()
    val isDiverged: Boolean get() = error == null && included.isNotEmpty() && reversed.isNotEmpty()

    companion object {
        val EMPTY = ComparisonCommits()
        const val DEFAULT_LIMIT = 50

        fun unavailable(reason: String): ComparisonCommits = ComparisonCommits(error = reason)
    }
}

internal data class CommitLogQueryResult(
    val commits: List<ComparisonCommit> = emptyList(),
    val truncated: Boolean = false,
    val error: String? = null,
)

internal fun combineComparisonCommitLogs(
    included: CommitLogQueryResult,
    reversed: CommitLogQueryResult? = null,
): ComparisonCommits {
    val failure = included.error ?: reversed?.error
    if (failure != null) return ComparisonCommits.unavailable(failure)
    return ComparisonCommits(
        included = included.commits,
        includedTruncated = included.truncated,
        reversed = reversed?.commits.orEmpty(),
        reversedTruncated = reversed?.truncated ?: false,
    )
}

internal data class ComparisonCommitRow(
    val commit: ComparisonCommit,
    val reversed: Boolean,
    val relativeTime: String,
    val bodyPreview: String?,
    val tooltipHtml: String,
)

internal data class ComparisonCommitsPresentation(
    val visible: Boolean,
    val headerTitle: String,
    val countBadge: String,
    val rangeSummary: String,
    val warningBanner: String?,
    val canSwap: Boolean,
    val tip: String?,
    val rows: List<ComparisonCommitRow>,
    val footerNote: String?,
)

private val UTC_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)
private val UTC_DATETIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

/**
 * Parses `git log --format=%x1e%H%x1f%h%x1f%at%x1f%an%x1f%s%x1f%b` output into [ComparisonCommit] entries.
 */
internal fun parseComparisonCommitsOutput(output: String): List<ComparisonCommit> {
    if (output.isBlank()) return emptyList()
    return output
        .split('\u001e')
        .mapNotNull { record ->
            val trimmed = record.trim('\r', '\n')
            if (trimmed.isBlank()) return@mapNotNull null
            val parts = trimmed.split('\u001f', limit = 6)
            if (parts.size < 5) return@mapNotNull null
            val hash = parts[0].trim()
            if (hash.isEmpty()) return@mapNotNull null
            val shortHash = parts[1].trim().ifEmpty { hash.take(7) }
            val timestampSeconds = parts[2].trim().toLongOrNull() ?: 0L
            val author = parts[3].trim()
            val subject = parts[4].trim()
            val body = parts.getOrNull(5)?.trim().orEmpty()
            ComparisonCommit(
                hash = hash,
                shortHash = shortHash,
                subject = subject,
                body = body,
                author = author,
                timestampSeconds = timestampSeconds,
            )
        }
}

internal fun formatRelativeTime(
    timestampSeconds: Long,
    nowEpochSeconds: Long,
): String {
    if (timestampSeconds <= 0L) return ""
    val delta = nowEpochSeconds - timestampSeconds
    return when {
        delta < 60L -> "just now"
        delta < 3_600L -> "${delta / 60L}m ago"
        delta < 86_400L -> "${delta / 3_600L}h ago"
        delta < 604_800L -> "${delta / 86_400L}d ago"
        delta < 2_592_000L -> "${delta / 604_800L}w ago"
        else -> UTC_DATE_FORMAT.format(Instant.ofEpochSecond(timestampSeconds))
    }
}

internal fun resolveComparisonCommitsPresentation(
    mode: ReviewDiffMode,
    validationError: String?,
    previewActive: Boolean,
    previewRequest: ReviewDiffRequest?,
    previewSnapshot: ReviewSnapshot?,
    previewLoading: Boolean,
    previewError: String?,
    reloaderRequest: ReviewDiffRequest?,
    reviewSnapshot: ReviewSnapshot?,
    reviewLoading: Boolean,
    reviewError: String?,
    nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
): ComparisonCommitsPresentation =
    when {
        mode == ReviewDiffMode.LOCAL ->
            buildComparisonCommitsPresentation(mode, null, null, loading = false, error = null, nowEpochSeconds)
        validationError != null ->
            buildComparisonCommitsPresentation(mode, null, null, loading = false, error = validationError, nowEpochSeconds)
        previewActive && previewRequest?.mode == mode -> {
            val snap = previewSnapshot?.takeIf { it.comparison.request == previewRequest }
            buildComparisonCommitsPresentation(
                mode = mode,
                comparison = snap?.comparison,
                commits = snap?.commits,
                loading = previewLoading,
                error = previewError.takeIf { !previewLoading },
                nowEpochSeconds = nowEpochSeconds,
            )
        }
        !previewActive && reloaderRequest?.mode == mode -> {
            val snap = reviewSnapshot?.takeIf { (reviewLoading || reviewError == null) && it.comparison.request == reloaderRequest }
            buildComparisonCommitsPresentation(
                mode = mode,
                comparison = snap?.comparison,
                commits = snap?.commits,
                loading = reviewLoading,
                error = reviewError.takeIf { !reviewLoading },
                nowEpochSeconds = nowEpochSeconds,
            )
        }
        else ->
            buildComparisonCommitsPresentation(mode, null, null, loading = true, error = null, nowEpochSeconds)
    }

internal fun buildComparisonCommitsPresentation(
    mode: ReviewDiffMode,
    comparison: ReviewComparison?,
    commits: ComparisonCommits?,
    loading: Boolean,
    error: String?,
    nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
): ComparisonCommitsPresentation {
    if (mode == ReviewDiffMode.LOCAL) {
        return ComparisonCommitsPresentation(
            visible = false,
            headerTitle = "Included commits",
            countBadge = "",
            rangeSummary = "",
            warningBanner = null,
            canSwap = false,
            tip = null,
            rows = emptyList(),
            footerNote = null,
        )
    }

    if (loading && (comparison == null || commits == null || commits.error != null)) {
        return ComparisonCommitsPresentation(
            visible = true,
            headerTitle = "Included commits",
            countBadge = "Loading…",
            rangeSummary = "",
            warningBanner = null,
            canSwap = false,
            tip = null,
            rows = emptyList(),
            footerNote = null,
        )
    }

    if ((!loading && error != null) || comparison == null || commits == null) {
        return ComparisonCommitsPresentation(
            visible = true,
            headerTitle = "Included commits",
            countBadge = "Unavailable",
            rangeSummary = "",
            warningBanner = null,
            canSwap = false,
            tip = null,
            rows = emptyList(),
            footerNote = error ?: "Enter valid revisions to preview commits.",
        )
    }

    val req = comparison.request
    val baseShort = comparison.baseRevision?.take(7)
    val targetShort = comparison.targetRevision?.take(7)
    val baseDisplay = if (baseShort != null) "${req.base} ($baseShort)" else req.base
    val targetDisplay = if (targetShort != null) "${req.target} ($targetShort)" else req.target
    val rangeSummary =
        when (req.mode) {
            ReviewDiffMode.REVISIONS -> "$baseDisplay → $targetDisplay"
            ReviewDiffMode.MERGE_BASE -> {
                val mergeBaseDisplay = if (baseShort != null) "merge-base ($baseShort)" else "merge-base(${req.base}, ${req.target})"
                "$mergeBaseDisplay → $targetDisplay"
            }
            ReviewDiffMode.WORKING_TREE -> "$baseDisplay → working tree"
            ReviewDiffMode.LOCAL -> ""
        }

    if (commits.error != null) {
        return ComparisonCommitsPresentation(
            visible = true,
            headerTitle = "Included commits",
            countBadge = "Unavailable",
            rangeSummary = rangeSummary,
            warningBanner = null,
            canSwap = false,
            tip = null,
            rows = emptyList(),
            footerNote = commits.error,
        )
    }

    fun toRow(
        commit: ComparisonCommit,
        reversed: Boolean,
    ): ComparisonCommitRow {
        val relative = formatRelativeTime(commit.timestampSeconds, nowEpochSeconds)
        val bodyPreview =
            commit.body
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
        val tooltipHtml = buildTooltipHtml(commit, reversed)
        return ComparisonCommitRow(
            commit = commit,
            reversed = reversed,
            relativeTime = relative,
            bodyPreview = bodyPreview,
            tooltipHtml = tooltipHtml,
        )
    }

    val presentation =
        when {
            commits.isEmpty -> {
                val footer =
                    when (req.mode) {
                        ReviewDiffMode.WORKING_TREE -> "No commits between ${req.base} and HEAD (working tree changes only)."
                        else -> "No commits in this range."
                    }
                ComparisonCommitsPresentation(
                    visible = true,
                    headerTitle = "Included commits",
                    countBadge = "0 commits",
                    rangeSummary = rangeSummary,
                    warningBanner = null,
                    canSwap = false,
                    tip = null,
                    rows = emptyList(),
                    footerNote = footer,
                )
            }

            commits.isReversedOnly -> {
                val n = commits.reversed.size
                val plus = if (commits.reversedTruncated) "+" else ""
                val aheadOf = if (req.mode.usesWorkingTree) "HEAD" else "Target (${req.target})"
                val warning =
                    if (req.mode == ReviewDiffMode.MERGE_BASE) {
                        "Base (${req.base}) is ahead of Target (${req.target}) by $n$plus ${commitWord(n)} — the diff is empty."
                    } else {
                        "Base (${req.base}) is ahead of $aheadOf by $n$plus ${commitWord(n)} — these changes appear reversed in the diff."
                    }
                ComparisonCommitsPresentation(
                    visible = true,
                    headerTitle = "Included commits",
                    countBadge = "$n$plus reversed",
                    rangeSummary = rangeSummary,
                    warningBanner = warning,
                    canSwap = !req.mode.usesWorkingTree,
                    tip = null,
                    rows = commits.reversed.map { toRow(it, reversed = true) },
                    footerNote =
                        if (commits.reversedTruncated) {
                            "Showing the most recent $n reversed ${commitWord(n)}."
                        } else {
                            null
                        },
                )
            }

            commits.isDiverged -> {
                val inc = commits.included.size
                val incPlus = if (commits.includedTruncated) "+" else ""
                val rev = commits.reversed.size
                val revPlus = if (commits.reversedTruncated) "+" else ""
                val tip =
                    if (req.mode == ReviewDiffMode.REVISIONS) {
                        "Branches have diverged. Switch to Branch changes to review only what ${req.target} added since the merge base."
                    } else {
                        null
                    }
                val rows =
                    commits.included.map { toRow(it, reversed = false) } +
                        commits.reversed.map { toRow(it, reversed = true) }
                val footer =
                    if (commits.includedTruncated || commits.reversedTruncated) {
                        "Showing up to $inc included and $rev reversed commits."
                    } else {
                        null
                    }
                ComparisonCommitsPresentation(
                    visible = true,
                    headerTitle = "Included commits",
                    countBadge = "+$inc$incPlus / −$rev$revPlus",
                    rangeSummary = rangeSummary,
                    warningBanner = null,
                    canSwap = false,
                    tip = tip,
                    rows = rows,
                    footerNote = footer,
                )
            }

            else -> {
                val n = commits.included.size
                val plus = if (commits.includedTruncated) "+" else ""
                val suffix = if (req.mode.usesWorkingTree) " + working tree" else ""
                val badge = "$n$plus ${commitWord(n)}$suffix"
                ComparisonCommitsPresentation(
                    visible = true,
                    headerTitle = "Included commits",
                    countBadge = badge,
                    rangeSummary = rangeSummary,
                    warningBanner = null,
                    canSwap = false,
                    tip = null,
                    rows = commits.included.map { toRow(it, reversed = false) },
                    footerNote =
                        if (commits.includedTruncated) {
                            "Showing the most recent $n ${commitWord(n)}."
                        } else {
                            null
                        },
                )
            }
        }
    return if (loading) presentation.copy(countBadge = "Loading…") else presentation
}

private fun commitWord(count: Int): String = if (count == 1) "commit" else "commits"

private fun buildTooltipHtml(
    commit: ComparisonCommit,
    reversed: Boolean,
): String =
    buildString {
        append("<html><body style='max-width:420px;'>")
        if (reversed) {
            append("<b>Reversed</b> — present in base, not in target<br/>")
        }
        append("<b>").append(escapeHtml(commit.subject)).append("</b>")
        if (commit.body.isNotBlank()) {
            append("<br/><br/>").append(escapeHtml(commit.body).replace("\n", "<br/>"))
        }
        append("<br/><br/><code>").append(escapeHtml(commit.hash)).append("</code>")
        if (commit.author.isNotBlank()) {
            append(" · ").append(escapeHtml(commit.author))
        }
        if (commit.timestampSeconds > 0L) {
            append(" · ").append(escapeHtml(UTC_DATETIME_FORMAT.format(Instant.ofEpochSecond(commit.timestampSeconds))))
        }
        append("</body></html>")
    }

private fun escapeHtml(text: String): String =
    buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
