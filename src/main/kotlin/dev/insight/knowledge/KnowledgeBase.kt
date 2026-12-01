package dev.insight.knowledge

import com.intellij.openapi.diagnostic.logger
import dev.insight.core.runCatchingReported
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

private val LOG = logger<KnowledgeBase>()

/** Notified after every submitted op, accepted or rejected, with the entry and the resulting state. */
fun interface KnowledgeListener {
    fun onEntry(entry: LedgerEntry, state: KnowledgeState)

    /** The stored ledger changed outside this base (a checkout, a manual edit); [state] is the replay of the new one. */
    fun onReload(state: KnowledgeState) {}
}

/**
 * Loads and replays [store] on construction. [submit] refreshes from the store before asking the [guard] to judge an op
 * and retries if the ledger changes before append. An appended entry advances the state and notifies listeners.
 * [reload] picks up a ledger replaced from outside (a branch checkout) and notifies listeners too, so views opened on
 * this base keep following it.
 * Listener cancellation propagates after the new view has been published.
 * Reads of the in-memory view never block.
 */
class KnowledgeBase(
    private val store: KnowledgeStore,
    private val guard: RatchetGuard,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val listeners = CopyOnWriteArrayList<KnowledgeListener>()
    private val distillOffsets = mutableMapOf<List<String>, Int>()
    @Synchronized internal fun distillOffset(scope: List<String>): Int = distillOffsets[scope] ?: 0
    @Synchronized internal fun setDistillOffset(scope: List<String>, offset: Int) {
        if (offset == 0) distillOffsets.remove(scope) else distillOffsets[scope.toList()] = offset
    }
    @Volatile private var view = store.load().sortedBy { it.seq }.let { View(it, KnowledgeState.replay(it)) }
    private val published = AtomicLong()

    fun snapshot(): KnowledgeState = view.state
    fun entries(): List<LedgerEntry> = view.entries

    /** Counts every change of the view, entry or reload; unlike the last seq it differs after a replaced ledger of the same length. */
    val version: Long get() = published.get()

    /**
     * Rereads the store and publishes it when it differs from the view, under the same lock as [submit] so a concurrent
     * submission is never lost or overwritten. Returns whether the view changed. Store failures propagate and leave the
     * view as it was.
     */
    suspend fun reload(): Boolean = mutex.withLock {
        val ordered = store.loadReadOnly().sortedBy { it.seq }
        if (ordered == view.entries) return@withLock false
        publishReloaded(ordered)
        true
    }

    private fun publishReloaded(ordered: List<LedgerEntry>): View {
        val next = View(ordered, KnowledgeState.replay(ordered))
        view = next
        published.incrementAndGet()
        listeners.forEach { listener ->
            runCatchingReported(LOG, "Knowledge listener failed on reload") { listener.onReload(next.state) }
        }
        return next
    }

    /** Judges, records and (when accepted) applies [op] by [actor]; returns the recorded entry. Store failures propagate. */
    suspend fun submit(op: KnowledgeOp, actor: String): LedgerEntry = mutex.withLock {
        var before: View
        var entry: LedgerEntry
        do {
            val stored = store.load()
            val ordered = stored.sortedBy { it.seq }
            before = view.takeIf { it.entries == ordered } ?: publishReloaded(ordered)
            val verdict = guard.check(before.state, op, actor)
            currentCoroutineContext().ensureActive()
            entry = LedgerEntry((before.entries.lastOrNull()?.seq ?: 0) + 1, op, actor, clock(), verdict)
        } while (!store.appendIfUnchanged(stored, entry))

        val after = if (entry.verdict.accepted) before.state.apply(op) else before.state
        view = View(before.entries + entry, after)
        published.incrementAndGet()
        listeners.forEach { listener ->
            runCatchingReported(LOG, "Knowledge listener failed on entry ${entry.seq}") { listener.onEntry(entry, after) }
        }
        entry
    }

    /** Adds [listener]; the returned function removes it. */
    fun addListener(listener: KnowledgeListener): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    private data class View(val entries: List<LedgerEntry>, val state: KnowledgeState)
}
