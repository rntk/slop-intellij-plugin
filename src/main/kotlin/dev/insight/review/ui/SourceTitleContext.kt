package dev.insight.review.ui

import com.intellij.openapi.project.Project
import dev.insight.agent.SourceSide
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.capturedSourcePick
import dev.insight.context.reviewDiffPick
import dev.insight.diff.ReviewFile
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import javax.swing.JComponent
import javax.swing.JPopupMenu

/** What the review hands a Context picker opened on [file] (lines [lines] of it): its destinations, wall openers and canvas opener. */
internal fun hostContextData(
    host: AtomsContextHost,
    file: ReviewSource,
    lines: IntRange? = null,
): ContextData {
    val data = ContextData()
    host.reviewDestinations().takeIf { it.isNotEmpty() }?.let { data.put(ContextKeys.REVIEW_DESTINATIONS, it) }
    host.summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    putReviewWallOpeners(data, listOf(file), host.openOnWall)
    host.openOnCanvas?.let { open ->
        val node = fileContextNode(file, lines)
        data.put(ContextKeys.OPEN_ON_CANVAS) { context -> open(node.copy(lines = context.lines ?: node.lines)) }
    }
    return data
}

/**
 * The Context picker's scopes for [file], with the 1-based [lines] (such as a declaration) selected when given, and the review's
 * callbacks in [host] so the pick can go on to the canvas, the walls and the review's other views.
 */
internal fun sourceRangeContextPick(
    project: Project,
    file: ReviewSource,
    lines: IntRange?,
    host: AtomsContextHost = AtomsContextHost(),
    /** The 1-based line the pick is at, when not the first of [lines]. */
    line: Int? = lines?.first,
): ContextPick? {
    val data = hostContextData(host, file, lines)
    val scopes =
        when (file) {
            is ReviewFile ->
                reviewDiffPick(
                    project,
                    ContextOrigin.OTHER,
                    file,
                    line,
                    if (file.after == null) SourceSide.BEFORE else SourceSide.AFTER,
                    listOf(file),
                    data,
                    lines,
                ).candidates
            is PatchSource -> singleFilePickerScopes(project, file, data)
            else ->
                file.text
                    ?.let { capturedSourcePick(project, ContextOrigin.OTHER, file.path, file.absolutePath, it, line, data, lines) }
                    ?.candidates
                    .orEmpty()
        }
    return if (scopes.isEmpty()) null else ContextPick(ContextOrigin.OTHER, scopes, data)
}

/**
 * The menu of a source title: Context… for [file] (and [lines] of it). Null without a [project]. Built when first opened, so
 * a card with many titles pays nothing for the ones nobody right-clicks.
 */
internal fun sourceContextMenu(
    project: Project?,
    file: ReviewSource,
    lines: IntRange? = null,
    host: AtomsContextHost? = null,
    line: Int? = lines?.first,
): (() -> JPopupMenu)? {
    if (project == null) return null
    return {
        JPopupMenu().also { menu ->
            addReviewContextItem(menu, project) { sourceRangeContextPick(project, file, lines, host ?: AtomsContextHost(), line) }
        }
    }
}

/** Gives [this] and everything in it the popup [menu] builds on first use; a title opens it with a right click. */
internal fun JComponent.installTitleMenu(menu: (() -> JPopupMenu?)?) {
    if (menu == null) return
    val shared = LazyPopupMenu { menu() ?: JPopupMenu() }

    fun install(part: java.awt.Component) {
        if (part is JComponent) part.componentPopupMenu = shared
        if (part is java.awt.Container) part.components.forEach(::install)
    }
    install(this)
}
