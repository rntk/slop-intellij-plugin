package dev.insight.context

import dev.insight.agent.SourceSide
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewSource

/** Associates an embedded source location with the review only while its evidence matches. */
internal fun embeddedPickerEvidence(
    location: ReviewCodeLocation,
    files: List<ReviewSource>,
    summaryActions: ContextSummaryActions?,
): ContextData {
    val data = ContextData()
    location.reviewFile?.let { data.put(ContextKeys.REVIEW_FILE, it) }
    val file =
        files.firstOrNull { file ->
            when (file) {
                is ReviewFile -> {
                    val before = location.side == SourceSide.BEFORE
                    val path = if (before) file.previousPath ?: file.path else file.path
                    val captured = location.reviewFile
                    if (captured != null) {
                        file.path == captured.path && file.fingerprint == captured.fingerprint
                    } else {
                        path == location.path && location.isIn(file) { if (before) file.before else file.after }
                    }
                }
                else -> file.path == location.path && location.isIn(file)
            }
        } ?: return data
    if (file is ReviewFile) data.put(ContextKeys.REVIEW_FILE, file)
    summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    return data
}
