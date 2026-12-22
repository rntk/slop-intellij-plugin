package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.JBUI
import dev.insight.agent.SourceSide
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.ReviewFile
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.sourceLineCount
import javax.swing.JComponent

/**
 * The IDE's own viewers for a whole file or diff, shared by the floating previews that show one: the native diff
 * viewer for a diff review's file, else a read-only editor over the file's text.
 */
internal object SourcePreviewViewers {
    /** A native viewer of [source]; the caller disposes it. */
    fun create(
        source: ReviewSource,
        project: Project?,
    ): JComponent =
        if (source is ReviewFile) {
            DiffFileEditor(source, project)
        } else {
            val text = source.text.orEmpty()
            DiffSourceEditor(
                ReviewSourceBlock(
                    ReviewSourceRange(source.path, 1, maxOf(1, sourceLineCount(text)), SourceSide.CURRENT),
                    text,
                    fullText =
                        dev.insight.review.SourceFullText
                            .of(text),
                    absolutePath = source.absolutePath,
                ),
                project,
            )
        }

    /** Whether [create] can show all of [source]: a diff it can't open as one, such as a bare patch, it can't. */
    fun supports(source: ReviewSource): Boolean = source is ReviewFile || (source !is PatchSource && source.text != null)

    /** The height that shows all of [viewer]'s content without scrolling. */
    fun naturalHeight(viewer: JComponent): Int =
        when (viewer) {
            is DiffSourceEditor -> viewer.editor.lineHeight * maxOf(1, viewer.editor.document.lineCount) + JBUI.scale(20)
            is DiffFileEditor -> {
                val editors = viewer.editors
                val lines = maxOf(viewer.estimatedPreviewLineCount, editors.maxOfOrNull { it.document.lineCount } ?: 0)
                (editors.firstOrNull()?.lineHeight ?: JBUI.scale(18)) * lines + JBUI.scale(64)
            }
            else -> viewer.preferredSize.height
        }

    /** The width that shows [viewer]'s longest line, or null when only the viewer itself knows, as a diff viewer does. */
    fun naturalWidth(viewer: JComponent): Int? =
        when (viewer) {
            is DiffSourceEditor ->
                viewer.editor.gutterComponentEx.preferredSize.width +
                    viewer.editor.contentComponent.preferredSize.width +
                    viewer.editor.scrollPane.verticalScrollBar.preferredSize.width +
                    JBUI.scale(8)
            else -> null
        }

    /** Scales [viewer]'s text to [zoom], for hosts drawn at a zoom of their own. */
    fun zoom(
        viewer: JComponent,
        zoom: Double,
    ) {
        when (viewer) {
            is DiffSourceEditor -> viewer.zoomText(zoom)
            is DiffFileEditor -> viewer.zoomText(zoom)
        }
    }
}

/** Access-ordered cache that detaches and disposes its viewers when they are released. */
internal class ViewerLru<K, V : JComponent>(
    private val keepIdle: Int,
) {
    private val viewers = LinkedHashMap<K, V>(8, 0.75f, true)

    fun getOrCreate(
        key: K,
        create: () -> V,
    ): V = viewers.getOrPut(key, create)

    fun trim(active: Set<K>) {
        val idle = viewers.keys.filter { it !in active }
        for (key in idle.take((idle.size - keepIdle).coerceAtLeast(0))) {
            viewers.remove(key)?.let(::release)
        }
    }

    fun clear() {
        viewers.values.forEach(::release)
        viewers.clear()
    }

    private fun release(viewer: V) {
        viewer.parent?.remove(viewer)
        (viewer as? Disposable)?.let(Disposer::dispose)
    }
}
