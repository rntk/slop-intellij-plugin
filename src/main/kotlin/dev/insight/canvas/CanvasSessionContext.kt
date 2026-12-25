package dev.insight.canvas

import com.intellij.openapi.project.Project
import dev.insight.context.ContextPick
import dev.insight.core.ProjectPaths
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.review.ui.captureReportLinkContextPick

/**
 * The picker's scopes for the root file or directory of a saved session at [rootPath] (relative to the project or absolute), built
 * in a read action. Null when the root no longer exists.
 */
internal fun sessionRootContextPick(
    project: Project,
    rootPath: String,
): ContextPick? {
    val file = ProjectPaths.findRelativeOrAbsolute(project, rootPath)?.takeIf { it.isValid } ?: return null
    val kind = if (file.isDirectory) ReportTargetKind.DIRECTORY else ReportTargetKind.FILE
    return captureReportLinkContextPick(
        project,
        kind,
        ProjectPaths.relative(project, file.path),
        lines = null,
        reviewFiles = emptyList(),
        summaryTree = null,
        reviewDestinations = emptyMap(),
        summaryActions = null,
        openOnWall = null,
        openOnCanvas = null,
        absolutePath = file.path,
    )()
}
