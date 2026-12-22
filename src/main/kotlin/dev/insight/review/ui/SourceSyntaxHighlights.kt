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
import dev.insight.core.Hashing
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
    private class Entry(
        val key: SyntaxKey,
        val ref: WeakReference<SourceTextView>,
    )

    private val cached = SyntaxSpanCache()
    private val pending = linkedSetOf<SyntaxKey>()
    private val attached = mutableListOf<Entry>()
    private var ownedScope: CoroutineScope? = null
    private var worker: Job? = null
    private var subscribed = false
    private var disposed = false
    private var generation = 0

    fun attach(
        path: String,
        view: SourceTextView,
    ) {
        val text = view.text
        if (disposed || text.isNullOrEmpty()) return
        val key = SyntaxKey(path, Hashing.sha256Of(text))
        attached.removeAll { it.ref.get() == null }
        attached += Entry(key, WeakReference(view))
        cached[key]?.let {
            view.syntaxSpans = it.spans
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
        pending += key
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
                    val key = pending.first()
                    try {
                        val view = attached.firstNotNullOfOrNull { if (it.key == key) it.ref.get() else null } ?: continue
                        val text = view.text ?: continue
                        val lineCount = view.lineCount
                        val result =
                            runCatchingReported(LOG, "Could not highlight ${key.path}") {
                                withContext(Dispatchers.Default) {
                                    val spans = readAction { WallSyntax.side(project, key.path, text, lineCount, scheme)?.spans }
                                    SyntaxSpans(spans)
                                }
                            }.getOrNull() ?: SyntaxSpans(null)
                        if (gen == generation && !disposed) {
                            cached[key] = result
                            attached.removeAll { it.ref.get() == null }
                            for (entry in attached) {
                                if (entry.key == key) entry.ref.get()?.syntaxSpans = result.spans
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
        attached.removeAll { it.ref.get() == null }
        attached.mapTo(pending) { it.key }
        startWorker()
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
    }
}

internal data class SyntaxKey(
    val path: String,
    val fingerprint: String,
)

internal class SyntaxSpans(
    val spans: List<List<WallSpan>>?,
) {
    // Estimate row lists, backing arrays, span objects and styles off the EDT.
    val bytes = spans?.sumOf { 64L + 64L * it.size } ?: 0L
}

internal class SyntaxSpanCache(
    private val maxBytes: Long = 16L * 1024 * 1024,
) {
    private val entries = LinkedHashMap<SyntaxKey, SyntaxSpans>(64, 0.75f, true)
    private var bytes = 0L

    operator fun get(key: SyntaxKey): SyntaxSpans? = entries[key]

    operator fun set(
        key: SyntaxKey,
        value: SyntaxSpans,
    ) {
        entries.remove(key)?.let { bytes -= weight(key, it) }
        val added = weight(key, value)
        if (added > maxBytes) return
        entries[key] = value
        bytes += added
        while (bytes > maxBytes || entries.size > 200) {
            val oldest = entries.entries.first()
            bytes -= weight(oldest.key, oldest.value)
            entries.remove(oldest.key)
        }
    }

    fun clear() {
        entries.clear()
        bytes = 0L
    }

    private fun weight(
        key: SyntaxKey,
        value: SyntaxSpans,
    ) = 192L + 2L * (key.path.length + key.fingerprint.length) + value.bytes
}
