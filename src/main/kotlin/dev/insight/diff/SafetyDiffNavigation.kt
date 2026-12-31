package dev.insight.diff

import com.intellij.diff.DiffManager
import com.intellij.openapi.project.Project
import dev.insight.model.ReviewFile
import dev.insight.review.EvidenceLine
import dev.insight.review.LineTrace
import dev.insight.review.safety.SafetyLocation

/** Opens [file]'s native diff at the lines of [location] on their side, highlighted. */
internal fun openSafetyFinding(
    project: Project,
    file: ReviewFile,
    location: SafetyLocation,
    session: (() -> ReviewDiffSession?)? = null,
) {
    val trace = safetyFindingTrace(file, location)
    if (trace == null) {
        DiffManager.getInstance().showDiff(project, createDiffRequest(project, file, session))
    } else {
        showDiffLines(project, file, trace, session)
    }
}

/** The lines to show; null when none are known, or when the diff shows the patch itself, whose lines are not the file's. */
internal fun safetyFindingTrace(
    file: ReviewFile,
    location: SafetyLocation,
): LineTrace? {
    if (file.before == null || file.after == null) return null
    val lines = location.highlightLines() ?: return null
    return LineTrace(file.path, file.path, "", emptyList(), lines.map { EvidenceLine(location.side, it, "", diff = true) })
}
