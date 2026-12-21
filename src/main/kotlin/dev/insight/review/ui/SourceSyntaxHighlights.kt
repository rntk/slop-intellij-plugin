package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.project.Project
import dev.insight.core.runCatchingReported
import dev.insight.review.wall.WallSpan
import dev.insight.review.wall.WallSyntax
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/**
 * Computes, caches, and applies IDE lexer-based syntax highlighting to [SourceTextView]s across zoom rebuilds and
 * color-scheme changes.
 */
internal class SourceSyntaxHighlights(
    private val project: Project?,
) : Disposable {
    private data class Key(
        val path: String,
        val text: String,
    )

    private class Entry(
        val key: Key,
        val ref: WeakReference<SourceTextView>,
    )

    /** Spans by file text, least recently used first; bounded since keys hold whole file texts. */
    private val cached =
        object : LinkedHashMap<Key, List<List<WallSpan>>?>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, List<List<WallSpan>>?>): Boolean = size > MAX_CACHED
        }
    private val pending = linkedMapOf<Key, Int>()
    private val attached = mutableListOf<Entry>()
    private var ownedScope: CoroutineScope? = null
    private var worker: Job? = null
    private var subscribed = false
    private var disposed = false
    private var generation = 0

    fun attach(
        path: String,
        text: String?,
        view: SourceTextView,
    ) {
        if (disposed || text.isNullOrEmpty()) return
        val key = Key(path, text)
        attached.removeAll { it.ref.get() == null }
        attached += Entry(key, WeakReference(view))
        if (key in cached) {
            view.syntaxSpans = cached[key]
            return
        }
        val app = ApplicationManager.getApplication() ?: return
        if (!subscribed) {
            subscribed = true
            val bus = project?.messageBus ?: app.messageBus
            bus.connect(this).subscribe(
                EditorColorsManager.TOPIC,
                EditorColorsListener {
                    app.invokeLater({ if (!disposed) rehighlight() }, ModalityState.any())
                },
            )
        }
        pending.putIfAbsent(key, view.lineCount)
        startWorker()
    }

    private fun startWorker() {
        if (pending.isEmpty() || worker?.isActive == true) return
        val scope = ownedScope ?: uiCoroutineScope(project).also { ownedScope = it }
        worker =
            scope.launch(ModalityState.defaultModalityState().asContextElement()) {
                while (pending.isNotEmpty()) {
                    ensureActive()
                    val gen = generation
                    val scheme = EditorColorsManager.getInstance().globalScheme
                    val (key, lineCount) = pending.entries.first()
                    try {
                        val spans =
                            runCatchingReported(LOG, "Could not highlight ${key.path}") {
                                withContext(Dispatchers.Default) {
                                    readAction { WallSyntax.side(project, key.path, key.text, lineCount, scheme)?.spans }
                                }
                            }.getOrNull()
                        if (gen == generation && !disposed) {
                            cached[key] = spans
                            attached.removeAll { it.ref.get() == null }
                            for (entry in attached) {
                                if (entry.key == key) entry.ref.get()?.syntaxSpans = spans
                            }
                        }
                    } finally {
                        if (gen == generation && !disposed) pending.remove(key)
                    }
                }
            }
    }

    private fun rehighlight() {
        generation++
        worker?.cancel()
        worker = null
        cached.clear()
        pending.clear()
        val live = attached.mapNotNull { entry -> entry.ref.get()?.let { entry.key to it } }
        attached.clear()
        for ((key, view) in live) attach(key.path, key.text, view)
    }

    fun clear() {
        generation++
        worker?.cancel()
        worker = null
        cached.clear()
        pending.clear()
        attached.clear()
    }

    override fun dispose() {
        disposed = true
        clear()
        ownedScope?.cancel()
        ownedScope = null
    }

    private companion object {
        val LOG = logger<SourceSyntaxHighlights>()

        /** Highlighted file texts kept; views showing more than this re-highlight the oldest when rebuilt. */
        const val MAX_CACHED = 200
    }
}
