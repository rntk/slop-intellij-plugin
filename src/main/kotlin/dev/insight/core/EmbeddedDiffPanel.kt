package dev.insight.core

import com.intellij.diff.DiffTool
import com.intellij.diff.FrameDiffTool
import com.intellij.diff.impl.DiffRequestProcessor
import com.intellij.diff.impl.DiffRequestProcessorListener
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.util.DiffUserDataKeysEx.ScrollToPolicy
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import javax.swing.JComponent

/** A diff viewer for one fixed [DiffRequest], embedded in a plugin component instead of a diff window or editor tab. */
interface EmbeddedDiffPanel : Disposable {
    val component: JComponent

    /** The viewer currently showing the request, or null before it is created. */
    val activeViewer: FrameDiffTool.DiffViewer?

    /** Calls [listener] on the EDT whenever the viewer is replaced, for example when the user switches diff tools. */
    fun addViewerChangedListener(
        parent: Disposable,
        listener: () -> Unit,
    )

    /** Shows the request with [tool], as the viewer's tool switcher does. EDT only. */
    fun switchToDiffTool(tool: DiffTool)
}

/** An [EmbeddedDiffPanel] showing [request]; dispose it (or register it with a parent) when its component goes away. */
fun createEmbeddedDiffPanel(
    project: Project?,
    request: DiffRequest,
): EmbeddedDiffPanel = RequestProcessorPanel(project, request)

private class RequestProcessorPanel(
    project: Project?,
    private val request: DiffRequest,
) : EmbeddedDiffPanel {
    private val processor =
        object : DiffRequestProcessor(project) {
            override fun updateRequest(
                force: Boolean,
                scrollToChangePolicy: ScrollToPolicy?,
            ) {
                applyRequest(request, force, scrollToChangePolicy)
            }
        }

    init {
        processor.updateRequest()
    }

    override val component: JComponent get() = processor.component

    override val activeViewer: FrameDiffTool.DiffViewer? get() = processor.activeViewer

    override fun addViewerChangedListener(
        parent: Disposable,
        listener: () -> Unit,
    ) {
        processor.addListener(
            object : DiffRequestProcessorListener {
                override fun onViewerChanged() = listener()
            },
            parent,
        )
    }

    override fun switchToDiffTool(tool: DiffTool) {
        // The processor switches tools from its own toolbar action; the method is not part of its public API.
        DiffRequestProcessor::class.java
            .getDeclaredMethod("switchToDiffTool", DiffTool::class.java)
            .apply { isAccessible = true }
            .invoke(processor, tool)
    }

    override fun dispose() = Disposer.dispose(processor)
}
