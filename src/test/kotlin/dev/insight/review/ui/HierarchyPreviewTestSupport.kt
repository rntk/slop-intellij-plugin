package dev.insight.review.ui

import com.intellij.openapi.Disposable
import dev.insight.diff.DiffFileEditor
import java.awt.Component
import javax.swing.JPanel

/** The files with a preview among [components], in the order shown. */
internal fun previewedPaths(components: List<Component>): List<String> =
    components
        .mapNotNull { it.name?.takeIf { name -> name.startsWith("hierarchy-preview:") } }
        .map { it.removePrefix("hierarchy-preview:") }

/** The native diff and source viewers among [components]. */
internal fun previewViewers(components: List<Component>): List<Disposable> =
    components.filterIsInstance<Disposable>().filter { it is DiffFileEditor || it is DiffSourceEditor }

internal fun isViewerDisposed(viewer: Disposable): Boolean =
    if (viewer is DiffFileEditor) viewer.isDisposed else (viewer as DiffSourceEditor).editor.isDisposed

/** Stands in for a viewer and reports its disposal. */
internal class ReleasingViewer(
    private val onDispose: () -> Unit,
) : JPanel(),
    Disposable {
    override fun dispose() = onDispose()
}
