package dev.insight.knowledge

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

private val LOG = logger<KnowledgeBase>()

/** Notified after every submitted op, accepted or rejected, with the entry and the resulting state. */
fun interface KnowledgeListener {
    fun onEntry(
        entry: LedgerEntry,
        state: KnowledgeState,
    )

    /** A changed ledger was loaded successfully, or the ledger recovered after a failed reload. */
    fun onReload(state: KnowledgeState) {}

    /** The last successfully loaded state is still available after a failed reload. */
    fun onReloadFailed() {}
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

    @Synchronized internal fun setDistillOffset(
        scope: List<String>,
        offset: Int,
    ) {
        if (offset == 0) distillOffsets.remove(scope) else distillOffsets[scope.toList()] = offset
    }

    /**
     * A ledger whose accepted entries cannot all apply stays readable without them; [reloadError] reports it and [submit]
     * refuses to append until it is repaired.
     */
    @Volatile private var view =
        store.load().sortedBy { it.seq }.let { entries ->
            val (state, problem) = KnowledgeState.replayLeniently(entries)
            View(entries, state, problem)
        }

    @Volatile var reloadError: String? = view.problem?.let { "Could not load the knowledge ledger: $it" }
        private set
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
    suspend fun reload(): Boolean =
        mutex.withLock {
            val next =
                try {
                    val ordered = store.loadReadOnly().sortedBy { it.seq }
                    if (ordered == view.entries && view.problem == null) view else View(ordered, KnowledgeState.replay(ordered))
                } catch (e: Exception) {
                    if (e is CancellationException || e is ControlFlowException) throw e
                    reloadError = "Could not reload the knowledge ledger: ${describeFailure(e)}"
                    listeners.forEach { listener ->
                        runCatchingReported(LOG, "Knowledge listener failed on reload error") { listener.onReloadFailed() }
                    }
                    throw e
                }
            val changed = next !== view
            if (changed || reloadError != null) publishReloaded(next)
            changed
        }

    private fun publishReloaded(next: View): View {
        val changed = next !== view
        view = next
        reloadError = null
        if (changed) published.incrementAndGet()
        listeners.forEach { listener ->
            runCatchingReported(LOG, "Knowledge listener failed on reload") { listener.onReload(next.state) }
        }
        return next
    }

    /** Judges, records and (when accepted) applies [op] by [actor]; returns the recorded entry. Store failures propagate. */
    suspend fun submit(
        op: KnowledgeOp,
        actor: String,
    ): LedgerEntry =
        mutex.withLock {
            var before: View
            var entry: LedgerEntry
            do {
                val stored = store.load()
                val ordered = stored.sortedBy { it.seq }
                before =
                    view.takeIf { it.entries == ordered && it.problem == null }
                        ?: publishReloaded(View(ordered, KnowledgeState.replay(ordered)))
                val verdict = guard.check(before.state, op, actor)
                currentCoroutineContext().ensureActive()
                entry = LedgerEntry((before.entries.lastOrNull()?.seq ?: 0) + 1, op, actor, clock(), verdict)
            } while (!store.appendIfUnchanged(stored, entry))

            val after = if (entry.verdict.accepted) before.state.apply(op) else before.state
            view = View(before.entries + entry, after)
            reloadError = null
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

    /** [problem] describes the accepted entries a lenient replay skipped; such a view is never appended to. */
    private data class View(
        val entries: List<LedgerEntry>,
        val state: KnowledgeState,
        val problem: String? = null,
    )
}
