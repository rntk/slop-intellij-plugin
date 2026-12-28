package dev.insight.diff.walk.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import dev.insight.linkedtext.LineLinkMatch
import dev.insight.linkedtext.LinkedTextFollower
import dev.insight.linkedtext.LinkedTextLinks
import dev.insight.linkedtext.RenderedReport
import dev.insight.linkedtext.parseReportLinkHref
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.StringReader
import javax.swing.JComponent
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLDocument
import javax.swing.text.html.HTMLEditorKit

internal data class WalkNoteContent(
    val text: String,
    val links: List<LineLinkMatch>,
)

/** Projects the report's rendered text and anchors onto the canvas's plain, wrapped note text. */
internal fun walkNoteContent(report: RenderedReport): WalkNoteContent {
    val kit = HTMLEditorKit()
    val document = kit.createDefaultDocument() as HTMLDocument
    kit.read(StringReader(report.html), document, 0)
    val text = document.getText(0, document.length)
    val matches = mutableListOf<LineLinkMatch>()
    val anchors = document.getIterator(HTML.Tag.A)
    while (anchors.isValid) {
        val id = parseReportLinkHref(anchors.attributes.getAttribute(HTML.Attribute.HREF) as? String)
        val link = id?.let(report.links::getOrNull)
        if (link != null) matches += LineLinkMatch(anchors.startOffset, anchors.endOffset, link)
        anchors.next()
    }
    return WalkNoteContent(text, matches)
}

internal data class WalkNoteSource(
    val markdown: String,
    val rootPath: String?,
)

/** Resolves links only for the notes open on this canvas. All stored results and callbacks are EDT-owned. */
internal class WalkNoteLinks(
    private val project: Project,
    private val canvas: JComponent,
    private val onUpdated: (id: String) -> Unit,
) {
    private val links = project.service<LinkedTextLinks>()
    private val scope = uiCoroutineScope(project)
    private val notes = HashMap<String, Note>()
    private var paths = emptyList<String>()
    private val refresh: () -> Unit = { notes.forEach { (id, note) -> render(id, note) } }

    private class Note(
        val source: WalkNoteSource,
    ) {
        var job: Job? = null
        var result: WalkNoteContent? = null
        var follower: LinkedTextFollower? = null
    }

    fun show(
        sources: Map<String, WalkNoteSource>,
        extraPaths: List<String>,
    ) {
        val pathsChanged = paths != extraPaths
        paths = extraPaths
        notes.entries.removeIf { (id, note) ->
            val remove = pathsChanged || sources[id] != note.source
            if (remove) note.job?.cancel()
            remove
        }
        sources.forEach { (id, source) ->
            if (id !in notes) {
                val note = Note(source)
                notes[id] = note
                render(id, note)
            }
        }
    }

    fun content(id: String): WalkNoteContent? = notes[id]?.result

    fun follower(id: String): LinkedTextFollower? = notes[id]?.follower

    fun watch() = links.addListener(refresh)

    fun unwatch() = links.removeListener(refresh)

    private fun render(
        id: String,
        note: Note,
    ) {
        note.job?.cancel()
        val (markdown, rootPath) = note.source
        val extraPaths = paths
        note.job =
            scope.launch {
                try {
                    var rendered = links.cached(markdown, rootPath, extraPaths)
                    while (rendered == null) {
                        try {
                            rendered = links.render(markdown, rootPath, extraPaths)
                        } catch (_: CancellationException) {
                            ensureActive()
                        }
                    }
                    val resolved = rendered
                    note.result = walkNoteContent(resolved.rendered)
                    note.follower = LinkedTextFollower(project, scope, canvas, { null }, { resolved.index })
                    onUpdated(id)
                } catch (exception: Exception) {
                    if (exception is CancellationException || exception is ControlFlowException) throw exception
                    logger<WalkNoteLinks>().warn("Could not render walkthrough note links", exception)
                }
            }
    }

    fun dispose() {
        unwatch()
        scope.cancel()
        notes.clear()
    }
}
