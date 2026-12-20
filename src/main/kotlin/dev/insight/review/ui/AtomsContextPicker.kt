package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.ui.ClientProperty
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.capContext
import dev.insight.context.capturedSourcePick
import dev.insight.context.reviewDiffPick
import dev.insight.context.reviewFilesPreview
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.ReviewFile
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.SummaryNode
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomUnit
import java.awt.Component
import java.awt.Container
import javax.swing.JComponent
import javax.swing.JPopupMenu

/** Review-level callbacks that Atoms context menus and context pickers carry into other views. */
internal class AtomsContextHost(
    val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    val summaryActions: ContextSummaryActions? = null,
)

private val ATOMS_ENTRY_MENU = Key.create<Boolean>("insight.atoms.entry.menu")

/** Builds the Context picker scopes and review actions for an Atoms topic or group covering [files]. */
internal fun atomTopicContextPick(
    project: Project,
    label: String,
    files: List<ReviewSource>,
    host: AtomsContextHost,
): ContextPick? {
    if (files.isEmpty()) return null
    val data = ContextData()
    val destinations = host.reviewDestinations()
    if (destinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, destinations)
    host.summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    putReviewSources(data, files)
    putReviewWallOpeners(data, files, host.openOnWall)
    val single = files.singleOrNull()
    if (host.openOnCanvas != null && single != null) {
        val fileNode = fileContextNode(single)
        data.put(ContextKeys.OPEN_ON_CANVAS) { context -> host.openOnCanvas.invoke(fileNode.copy(lines = context.lines ?: fileNode.lines)) }
    }
    val topicScope =
        CodeContext(
            ContextScopeKind.CHANGE,
            label,
            null,
            null,
            null,
            SourceSide.CURRENT,
            reviewFilesPreview(files),
            files.all { it is PatchSource },
            files = files.map { it.path },
        )
    val scopes =
        if (single != null) {
            singleFilePickerScopes(project, single, data).ifEmpty { listOf(topicScope) }
        } else {
            listOf(topicScope)
        }
    return ContextPick(ContextOrigin.OTHER, scopes, data)
}

/** Builds the Context picker scopes and review actions for a single file or diff in Atoms. */
internal fun atomFileContextPick(
    project: Project,
    file: ReviewSource,
    host: AtomsContextHost,
): ContextPick? {
    val data = ContextData()
    val destinations = host.reviewDestinations()
    if (destinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, destinations)
    host.summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    putReviewWallOpeners(data, listOf(file), host.openOnWall)
    if (host.openOnCanvas != null) {
        val fileNode = fileContextNode(file)
        data.put(ContextKeys.OPEN_ON_CANVAS) { context -> host.openOnCanvas.invoke(fileNode.copy(lines = context.lines ?: fileNode.lines)) }
    }
    val scopes = singleFilePickerScopes(project, file, data)
    return if (scopes.isEmpty()) null else ContextPick(ContextOrigin.OTHER, scopes, data)
}

/** Builds the Context picker scopes and review actions for an Atoms block or cited sentence. */
internal fun atomPartContextPick(
    project: Project,
    file: ReviewSource,
    unit: AtomUnit,
    rows: AtomSentenceRows,
    host: AtomsContextHost,
    index: PatchLineIndex? = null,
): ContextPick? {
    val data = ContextData()
    val destinations = host.reviewDestinations()
    if (destinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, destinations)
    host.summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
    putReviewWallOpeners(data, listOf(file), host.openOnWall)

    val scopes =
        if (file is PatchSource && rows.kind == AtomKind.HUNK) {
            val patchIndex = index ?: PatchLineIndex(file.patch)
            val rawRows = rows.rows.flatMap { range -> range.filter { it in 1..patchIndex.lineCount } }
            val excerpt = rawRows.joinToString("\n") { patchIndex.rawLine(it - 1) }
            val afterLines = rawRows.mapNotNull { patchIndex.newLine(it - 1) }
            val beforeLines = rawRows.mapNotNull { patchIndex.oldLine(it - 1) }
            val side =
                when {
                    afterLines.isNotEmpty() -> SourceSide.AFTER
                    beforeLines.isNotEmpty() -> SourceSide.BEFORE
                    file.after == null -> SourceSide.BEFORE
                    else -> SourceSide.AFTER
                }
            val sideLines =
                when (side) {
                    SourceSide.AFTER -> afterLines
                    SourceSide.BEFORE -> beforeLines
                    SourceSide.CURRENT -> emptyList()
                }.takeIf { it.isNotEmpty() }?.let { it.min()..it.max() }

            if (host.openOnCanvas != null) {
                val fileNode = fileContextNode(file, sideLines)
                data.put(ContextKeys.OPEN_ON_CANVAS) { context ->
                    host.openOnCanvas.invoke(fileNode.copy(lines = context.lines ?: fileNode.lines))
                }
            }

            val primary =
                excerpt.takeIf { it.isNotEmpty() }?.let {
                    CodeContext(
                        ContextScopeKind.SELECTION,
                        atomScopeLabel(unit, rows),
                        file.path,
                        file.absolutePath,
                        sideLines,
                        side,
                        capContext(it),
                        isPatch = true,
                    )
                }
            val wider =
                if (file is ReviewFile) {
                    reviewDiffPick(project, ContextOrigin.OTHER, file, sideLines?.first, side, listOf(file), data).candidates
                } else {
                    singleFilePickerScopes(project, file, data)
                }
            listOfNotNull(primary) + wider
        } else {
            val lines = rows.rows.takeIf { it.isNotEmpty() }?.let { it.first().first..it.last().last } ?: unit.rows
            if (host.openOnCanvas != null) {
                val fileNode = fileContextNode(file, lines)
                data.put(ContextKeys.OPEN_ON_CANVAS) { context ->
                    host.openOnCanvas.invoke(fileNode.copy(lines = context.lines ?: fileNode.lines))
                }
            }
            val text = file.text
            val excerpt =
                if (text != null) {
                    if (rows.rows.isNotEmpty()) {
                        rows.rows.joinToString("\n") { lineExcerpt(text, it) }
                    } else {
                        lineExcerpt(text, lines)
                    }
                } else {
                    ""
                }
            val primary =
                excerpt.takeIf { it.isNotEmpty() }?.let {
                    CodeContext(
                        ContextScopeKind.SELECTION,
                        atomScopeLabel(unit, rows),
                        file.path,
                        file.absolutePath,
                        lines,
                        SourceSide.CURRENT,
                        capContext(it),
                    )
                }
            val wider =
                text
                    ?.let {
                        capturedSourcePick(project, ContextOrigin.OTHER, file.path, file.absolutePath, it, lines.first, data)
                            .candidates
                            .filterNot { candidate -> candidate.kind == ContextScopeKind.SELECTION && candidate.lines == lines }
                    }.orEmpty()
            listOfNotNull(primary) + wider
        }
    return if (scopes.isEmpty()) null else ContextPick(ContextOrigin.OTHER, scopes, data)
}

internal fun atomScopeLabel(
    unit: AtomUnit,
    rows: AtomSentenceRows,
): String = if (rows.wholeUnit) unitTitle(unit) else "${unitTitle(unit)} · ${rowsLabel(rows.rows, rows.kind)}"

/**
 * Installs a lazy popup [build] on [component] and its non-editor descendants, preserving any child block that already
 * registered its own Atoms entry menu (such as per-file blocks inside a topic preview card).
 */
internal fun installAtomsEntryMenu(
    component: JComponent,
    build: () -> JPopupMenu,
) {
    installAtomsEntryMenu(component, LazyPopupMenu(build))
}

/** A deferred preview inherits its loading placeholder's existing menu. */
internal fun installAtomsEntryMenu(
    component: JComponent,
    shared: JPopupMenu,
) {
    fun install(part: Component) {
        if (part is DiffFileEditor || part is DiffSourceEditor) return
        if (part is JComponent) {
            if (ClientProperty.get(part, ATOMS_ENTRY_MENU) == true) return
            ClientProperty.put(part, ATOMS_ENTRY_MENU, true)
            part.componentPopupMenu = shared
        }
        if (part is Container) part.components.forEach(::install)
    }
    install(component)
}
