package dev.insight.review.wall

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import dev.insight.core.runCatchingReported
import dev.insight.review.WallBlock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Queues and caches syntax colours on the EDT, yielding to write actions during each background read. */
internal class WallHighlights<K>(
    private val scope: CoroutineScope,
    private val repaint: (K) -> Unit,
) {
    private class Request(
        val block: WallBlock,
        val compute: () -> List<List<WallSpan>?>?,
    )

    private val pending = linkedMapOf<K, Request>()
    private val cached = mutableMapOf<K, Pair<WallBlock, List<List<WallSpan>?>?>>()
    private var worker: Job? = null

    fun rowSpans(
        key: K,
        block: WallBlock,
    ): List<List<WallSpan>?>? = cached[key]?.takeIf { it.first == block }?.second

    fun retain(keys: Set<K>) {
        pending.keys.retainAll(keys)
        cached.keys.retainAll(keys)
    }

    fun remove(key: K) {
        pending.remove(key)
        cached.remove(key)
    }

    fun clear() {
        worker?.cancel()
        worker = null
        pending.clear()
        cached.clear()
    }

    fun request(
        blocks: List<Pair<K, WallBlock>>,
        highlighter: WallHighlighter,
    ) {
        if (!scope.isActive) return
        for ((key, block) in blocks) {
            if (cached[key]?.first == block || pending[key]?.block == block) continue
            val compute = highlighter.prepare(block)
            if (compute == null) {
                pending.remove(key)
                cached[key] = block to null
            } else {
                pending[key] = Request(block, compute)
            }
        }
        if (pending.isEmpty() || worker?.isActive == true) return
        worker =
            scope.launch(ModalityState.defaultModalityState().asContextElement()) {
                while (pending.isNotEmpty()) {
                    ensureActive()
                    val (key, request) = pending.entries.first()
                    try {
                        val spans =
                            runCatchingReported(LOG, "Could not highlight ${request.block.path}") {
                                withContext(Dispatchers.Default) { readAction { request.compute() } }
                            }.getOrNull()
                        if (pending[key] === request) {
                            cached[key] = request.block to spans
                            repaint(key)
                        }
                    } finally {
                        if (pending[key] === request) pending.remove(key)
                    }
                }
            }
    }

    private companion object {
        val LOG = logger<WallHighlights<*>>()
    }
}
