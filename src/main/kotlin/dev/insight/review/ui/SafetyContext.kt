package dev.insight.review.ui

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.ui.awt.RelativePoint
import dev.insight.agent.SourceSide
import dev.insight.agent.findSourceFile
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKey
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.REVIEW_CONTEXT_FILES
import dev.insight.context.capturedSourcePick
import dev.insight.context.changeScope
import dev.insight.context.reviewDiffPick
import dev.insight.context.reviewFilesPreview
import dev.insight.model.PatchSource
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.model.sourceLineCount
import dev.insight.review.LineSide
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.SourceFullText
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyLocation
import dev.insight.ui.installContextKeys
import kotlinx.coroutines.CancellationException
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPopupMenu
import javax.swing.JTable

/*
 * Connects the Safety pages with the Context picker: what a row or a line of evidence means as a picked context, and the menu
 * and keys that offer it. The review's own views and actions come from the canvas page that holds the component.
 */

/** The files another view asked the Findings page to show; [label] names them for the reader. */
internal data class SafetyFileScope(
    val label: String,
    val paths: Set<String>,
)

/** The files of [context], named by its directory, its only file, or their number. */
internal fun safetyFileScope(context: CodeContext): SafetyFileScope {
    val label =
        when {
            context.kind == ContextScopeKind.DIRECTORY -> "${context.path.orEmpty().ifEmpty { "." }}/"
            else -> context.files.singleOrNull() ?: pluralCount(context.files.size, "file")
        }
    return SafetyFileScope(label, context.files.toSet())
}

/** A place in a reviewed [file] that a row stands for; [title] says what was found there. */
internal class SafetyPlace(
    val file: ReviewSource,
    val title: String? = null,
    /** The lines, or null for the whole file. Called off the EDT, since it may read the file. */
    val locate: () -> SafetyLocation? = { null },
)

/** The place of the evidence [rows] of [file], which in a diff are rows of the patch rather than lines. */
internal fun safetyEvidencePlace(
    file: ReviewSource,
    title: String,
    rows: IntRange,
) = SafetyPlace(file, title) {
    try {
        SafetyEvidence.of(file)?.location(rows)
    } catch (e: CancellationException) {
        throw e // Also an IllegalStateException.
    } catch (_: IllegalStateException) {
        null
    }
}

/** One side of a reviewed file, read only when an action or a preview needs it. */
private data class SafetyFullText(
    val file: ReviewSource,
    val before: Boolean,
) : SourceFullText {
    // The sides of a diff are told apart by the review file of the location.
    override fun isOf(source: ReviewSource): Boolean? = if (file is PatchSource) null else source == file

    override fun read(): String? =
        try {
            if (file is PatchSource) (if (before) file.before else file.after) else file.text
        } catch (e: CancellationException) {
            throw e // Also an IllegalStateException.
        } catch (_: IllegalStateException) {
            null
        }
}

private fun codeLocation(
    file: ReviewSource,
    line: Int,
    side: LineSide,
    column: Int = 0,
): ReviewCodeLocation {
    val before = file is PatchSource && side == LineSide.BEFORE
    val path = if (before) (file as PatchSource).previousPath ?: file.path else file.path
    return ReviewCodeLocation(
        path,
        SafetyFullText(file, before),
        line,
        column,
        file.absolutePath.takeIf { path == file.path },
        when {
            file !is PatchSource -> SourceSide.CURRENT
            before -> SourceSide.BEFORE
            else -> SourceSide.AFTER
        },
        file as? ReviewFile,
    )
}

/** The code at the 1-based evidence [row] and 0-based [column]; null for a row of a patch that shows no file line. */
internal fun safetyCodeLocation(
    evidence: SafetyEvidence,
    row: Int,
    column: Int,
): ReviewCodeLocation? {
    val location = evidence.location(row..row) ?: return null
    val line = location.lines?.first ?: return null
    // A row of a patch starts with its marker.
    val sourceColumn = if (evidence.isPatch) maxOf(0, column - 1) else column
    return codeLocation(evidence.file, line, location.side, sourceColumn)
}

/**
 * The pick of [places] shown in [owner]: the lines of a single place, its file when it has none, or the files of several.
 * Reads the review's actions at once, so call it on the EDT; the returned builder reads the files. Null without a place.
 */
internal fun captureSafetyPick(
    project: Project,
    owner: JComponent,
    places: List<SafetyPlace>,
): (() -> ContextPick?)? {
    val lead = places.firstOrNull()?.file ?: return null
    val files = places.map { it.file }.distinctBy { it.path }
    val data = ReviewCodeNavigation.reviewContext(owner, codeLocation(lead, 1, LineSide.AFTER))
    return if (files.size > 1) {
        { filesPick(files, places, data) }
    } else {
        { placePick(project, lead, places.singleOrNull(), data) }
    }
}

private fun placePick(
    project: Project,
    file: ReviewSource,
    place: SafetyPlace?,
    data: ContextData,
): ContextPick? {
    val found = place?.locate?.invoke()
    val location = codeLocation(file, found?.lines?.first ?: 1, found?.side ?: LineSide.AFTER)
    val text = location.text
    // A tool can name a line the file does not have. A diff without its full text still shows the line in the patch.
    val lines = found?.lines?.takeIf { it.first >= 1 && (text == null || it.first <= sourceLineCount(text)) }
    if (lines != null) {
        val pick = ReviewCodeNavigation.buildContextPick(project, location, data, lines) ?: return null
        val title = place.title ?: return pick
        val named = pick.candidates.map { if (it.kind == ContextScopeKind.SELECTION) it.copy(label = title) else it }
        return ContextPick(pick.origin, named, pick.data)
    }
    if (file is ReviewFile) {
        return reviewDiffPick(project, ContextOrigin.OTHER, file, null, file.defaultSide, data[REVIEW_CONTEXT_FILES], data)
    }
    return capturedSourcePick(project, ContextOrigin.OTHER, file.path, file.absolutePath, text ?: return null, null, data)
}

private fun filesPick(
    files: List<ReviewSource>,
    places: List<SafetyPlace>,
    lead: ContextData,
): ContextPick {
    // Only what serves any files of the review: the rest of the data is about the first file.
    val data = ContextData()

    fun <T : Any> keep(key: ContextKey<T>) = lead[key]?.let { data.put(key, it) }
    keep(ContextKeys.REVIEW_DESTINATIONS)
    keep(ContextKeys.SUMMARY_GENERATION)
    keep(ContextKeys.OPEN_ON_DIFFS_WALL)
    keep(ContextKeys.OPEN_ON_CODE_WALL)
    val byFile = places.groupBy { it.file.path }
    putReviewSources(data, files) { file ->
        byFile[file.path]
            ?.singleOrNull()
            ?.locate
            ?.invoke()
            ?.takeIf { it.side == LineSide.AFTER }
            ?.lines
    }
    val label = pluralCount(files.size, "file")
    val diffs = files.filterIsInstance<ReviewFile>()
    val scope =
        if (diffs.size == files.size) {
            changeScope(diffs, SourceSide.AFTER).copy(label = label)
        } else {
            CodeContext(
                ContextScopeKind.CHANGE,
                label,
                null,
                null,
                null,
                SourceSide.CURRENT,
                reviewFilesPreview(files),
                files = files.map { it.path },
            )
        }
    return ContextPick(ContextOrigin.OTHER, listOf(scope), data)
}

/** The pick of a project [path] outside the review, such as one a model read through a tool. Reads the file as it is now. */
internal fun projectFilePick(
    project: Project,
    path: String,
    lines: IntRange?,
): ContextPick? {
    val file = findSourceFile(project, path, null) ?: return null
    val text = FileDocumentManager.getInstance().getDocument(file)?.text ?: return null
    val known = lines?.takeIf { it.first in 1..sourceLineCount(text) }
    return capturedSourcePick(project, ContextOrigin.OTHER, path, file.path, text, known?.first, selection = known)
}

/** Adds Context… for [places] of [owner]; nothing when none of them is in the review. */
internal fun JPopupMenu.addSafetyContext(
    project: Project,
    owner: JComponent,
    at: RelativePoint?,
    places: List<SafetyPlace>,
) {
    val prepare = captureSafetyPick(project, owner, places) ?: return
    addReviewContextItem(this, project, at, prepare)
}

/**
 * Shows [menu] on a right-click, which first selects the row under it, and on the menu keys. The picker's shortcut opens the
 * picker of the menu's Context… item.
 */
internal fun JList<*>.installRowContext(menu: (RelativePoint) -> JPopupMenu) =
    installRowContext(
        this,
        rowAt = { point -> locationToIndex(point).takeIf { it >= 0 && getCellBounds(it, it)?.contains(point) == true } },
        bounds = { selectedIndex.takeIf { it >= 0 }?.let { getCellBounds(it, it) } },
        select = { if (!isSelectedIndex(it)) selectedIndex = it },
        menu,
    )

internal fun JTable.installRowContext(menu: (RelativePoint) -> JPopupMenu) =
    installRowContext(
        this,
        rowAt = { point -> rowAtPoint(point).takeIf { it >= 0 } },
        bounds = { selectedRow.takeIf { it >= 0 }?.let { getCellRect(it, 0, true) } },
        select = { if (!isRowSelected(it)) setRowSelectionInterval(it, it) },
        menu,
    )

private fun installRowContext(
    component: JComponent,
    rowAt: (Point) -> Int?,
    bounds: () -> Rectangle?,
    select: (Int) -> Unit,
    menu: (RelativePoint) -> JPopupMenu,
) {
    fun show(at: RelativePoint) {
        val shown = menu(at)
        if (shown.componentCount == 0) return
        val point = at.getPoint(component)
        shown.show(component, point.x, point.y)
    }
    component.addMouseListener(
        object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)

            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = rowAt(e.point) ?: return
                e.consume()
                select(row)
                show(RelativePoint(e))
            }
        },
    )
    installContextKeys(
        component,
        focusedBounds = bounds,
        showMenu = { at -> if (bounds() != null) show(at) },
        showPicker = { at -> if (bounds() != null) menu(at).pickContext(component, at) },
    )
}
