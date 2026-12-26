package dev.insight.canvas

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import dev.insight.agent.ChatBackend
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.FinishReason
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.Assert.assertNotNull
import java.awt.Container
import java.awt.Dimension
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.JLabel

internal fun relayout(container: Container) {
    container.doLayout()
    container.components.filterIsInstance<Container>().forEach(::relayout)
}

internal fun <T> runInCanvasBackground(block: suspend () -> T): T {
    val task = CoroutineScope(Dispatchers.Default).async { runCatching { block() } }
    try {
        PlatformTestUtil.waitWithEventsDispatching("Canvas work should finish", { task.isCompleted }, 30)
        return runBlockingWithTimeout { task.await() }.getOrThrow()
    } finally {
        task.cancel()
    }
}

internal fun canvasSessionFile(
    project: Project,
    file: PsiFile,
    session: CanvasSession? = null,
): CanvasSessionFile {
    val opened = runInCanvasBackground { openCanvasSessionFile(project, file.virtualFile, store = null) }
    assertNotNull("The file must be shown", opened)
    session?.let { opened!!.session = it }
    return opened!!
}

internal fun completing(text: String): CompletionFn = { Completion(text, finishReason = FinishReason.COMPLETE) }

internal fun testServices(
    store: CanvasSessionStore? = null,
    complete: CompletionFn? = null,
    chat: (CanvasActions, String) -> ChatBackend = { _, _ -> error("No chat requested") },
) = CanvasSessionServices(store, { complete ?: error("No completion requested") }, chatBackend = chat)

/** Shows [file] in a sized panel once it is ready, and disposes it after [test]. */
internal fun <T> withCanvasPanel(
    project: Project,
    file: CanvasSessionFile,
    session: CanvasSession = file.session,
    services: CanvasSessionServices = testServices(),
    loadChunk: Int = CANVAS_LOAD_CHUNK,
    size: Dimension = Dimension(1400, 900),
    test: (CanvasSessionPanel) -> T,
): T {
    val panel = CanvasSessionPanel(project, file, session, services, loadChunk) {}
    try {
        panel.size = size
        PlatformTestUtil.waitWithEventsDispatching("The canvas should load", { panel.ready }, 30)
        return test(panel)
    } finally {
        disposeAndFlush(panel)
    }
}

internal fun disposeAndFlush(panel: CanvasSessionPanel) {
    Disposer.dispose(panel)
    PlatformTestUtil.waitWithEventsDispatching(
        "Autosave flush should complete",
        { panel.lastFlushJob?.isCompleted != false },
        10,
    )
}

/** The first link of [source] leading to a symbol called [name], with that symbol. */
internal fun CanvasSessionController.link(
    source: CanvasSource,
    name: String,
): Pair<CanvasLink, Int> {
    for (link in source.links) {
        val target = link.targets.firstOrNull { node(it)?.name?.substringBefore('(') == name } ?: continue
        return link to target
    }
    error("No link to $name among ${source.links.map { it.targets.map { id -> node(id)?.name } }}")
}

internal fun CanvasSessionController.open(
    parentId: String,
    name: String,
): CanvasCard {
    val (link, target) = link(source(parentId)!!, name)
    return runInCanvasBackground { openSymbol(parentId, link.range.first, link.range.last + 1, target) }
}

/** Opens a card that is not open yet by clicking [name] on [parentId]'s card. */
internal fun CanvasSessionPanel.openByName(
    parentId: String,
    name: String,
): CanvasCard {
    val (link, target) = controller.link(controller.source(parentId)!!, name)
    val job = opener.openSymbol(parentId, link, target)
    PlatformTestUtil.waitWithEventsDispatching("The $name card should open", { job.isCompleted }, 30)
    return model.cards.last()
}

internal fun clickLabel(label: JLabel) =
    label.mouseListeners.forEach {
        it.mouseClicked(MouseEvent(label, MouseEvent.MOUSE_CLICKED, 0, InputEvent.BUTTON1_DOWN_MASK, 1, 1, 1, false, MouseEvent.BUTTON1))
    }

internal fun longClass(
    name: String,
    fields: Int = 100,
): String = "class $name {\n" + (1..fields).joinToString("") { "    int item$it = $it;\n" } + "}\n"

internal abstract class StubCanvasActions : CanvasActions {
    override fun source(cardId: String): CanvasSource? = null

    override fun target(id: Int): CanvasTarget? = null

    override suspend fun declarations(
        path: String,
        name: String,
    ): List<CanvasTarget> = emptyList()

    override suspend fun openSymbol(
        parentId: String,
        start: Int,
        end: Int,
        target: Int,
    ): CanvasCard = error("unused")

    override suspend fun openSelection(
        parentId: String,
        start: Int,
        end: Int,
    ): CanvasCard = error("unused")

    override suspend fun openFile(
        parentId: String,
        start: Int,
        end: Int,
        path: String,
    ): CanvasCard = error("unused")

    override suspend fun show(cardId: String) = Unit
}
