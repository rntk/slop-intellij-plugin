package dev.insight.knowledge

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import dev.insight.core.runCatchingReported
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.configuredDecisions
import dev.insight.knowledge.ide.VfsSyncedKnowledgeStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns the project's one [KnowledgeBase], stored under `<project base>/.insight/knowledge/` (see [FileKnowledgeStore]; writes
 * are kept in step with the VFS and open editors by [VfsSyncedKnowledgeStore]), and
 * the one slot a knowledge run (drift check, distillation, doc rendering) occupies, so only one runs at a time whichever
 * review tab started it. Holds no UI: views read [peek] and subscribe with [KnowledgeBase.addListener].
 *
 * The ledger is tracked in Git, so a checkout can replace or remove it behind the loaded base. The VFS events of the
 * ledger file (or of a directory above it) schedule a background [KnowledgeBase.reload], which publishes the new view
 * under the base's submission lock; views subscribed to the base follow it.
 *
 * The ratchet guard resolves the current Decisions configuration whenever it needs a meaning check, so opening a
 * project never touches the password safe.
 */
@Service(Service.Level.PROJECT)
class KnowledgeService(
    private val project: Project,
    private val scope: CoroutineScope,
) : Disposable {
    @Volatile private var base: KnowledgeBase? = null

    @Volatile private var directoryOverride: Path? = null
    private val running = AtomicReference<Job?>(null)
    private val reloadPending = AtomicBoolean(false)

    /** How long a burst of ledger events settles before the ledger is reread. */
    @Volatile internal var reloadDelayMs = 100L

    init {
        project.messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    val ledger = ledgerPath() ?: return
                    if (events.any { touchesLedger(it, ledger) }) scheduleReload()
                }
            },
        )
    }

    private fun ledgerPath(): String? =
        directory()
            ?.resolve(FileKnowledgeStore.LEDGER_FILE)
            ?.toAbsolutePath()
            ?.normalize()
            ?.toString()
            ?.replace('\\', '/')

    /**
     * Rereads the ledger in the background once the burst of events settles, if a base is loaded; an unloaded base reads
     * the current ledger when it is created. A damaged ledger keeps the old view until the next change.
     */
    internal fun scheduleReload() {
        if (base == null || !reloadPending.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                delay(reloadDelayMs)
            } finally {
                reloadPending.set(false)
            }
            runCatchingReported(LOG, "Could not reload the knowledge ledger") { base?.reload() }
        }
    }

    /** Where decisions come from; tests replace it. */
    @Volatile internal var decisions: suspend () -> DecisionFn? = { configuredDecisions() }

    /** The knowledge directory: [useDirectory]'s, else the project's, null for a project without a directory. */
    fun directory(): Path? = directoryOverride ?: project.basePath?.let { defaultKnowledgeDir(Path.of(it)) }

    /** Keeps the knowledge in [dir] (or back in the project's directory when null) from now on. Tests and special layouts. */
    @Synchronized internal fun useDirectory(dir: Path?) {
        directoryOverride = dir
        base = null
    }

    /** The knowledge base if it was loaded already; never reads files, so it is safe on the EDT. */
    fun peek(): KnowledgeBase? = base

    /**
     * The knowledge base, loading and replaying the ledger on first use (file IO: call off the EDT).
     * Throws [KnowledgeStoreException] for a damaged ledger and [IllegalStateException] for a project without a directory.
     */
    @Synchronized fun base(): KnowledgeBase {
        base?.let { return it }
        val dir = directory() ?: throw IllegalStateException("The project has no directory to keep knowledge in.")
        return KnowledgeBase(VfsSyncedKnowledgeStore(FileKnowledgeStore(dir)), RatchetGuard(::decide)).also { base = it }
    }

    private suspend fun decide(request: DecisionRequest): DecisionResponse {
        val fn = decisions() ?: throw IllegalStateException("decisions are not configured")
        return fn(request)
    }

    /** Whether a run holds the slot. */
    val busy: Boolean get() = running.get()?.isActive == true

    /** Takes the slot for [job]; false while another run holds it. */
    fun tryBegin(job: Job): Boolean {
        val current = running.get()
        return (current == null || !current.isActive) && running.compareAndSet(current, job)
    }

    /** Frees the slot if [job] holds it. */
    fun end(job: Job) {
        running.compareAndSet(job, null)
    }

    /** Wait for the current run, then exclude first loads until its storage has been removed. Call off EDT. */
    internal suspend fun resetLoaded(deleteStorage: (Path) -> Unit) {
        running.get()?.cancelAndJoin()
        synchronized(this) {
            try {
                deleteStorage(checkNotNull(directory()))
            } finally {
                base = null
            }
        }
    }

    /** Cancels the running run, whoever started it. What it already recorded stays in the ledger. */
    fun stop() {
        running.get()?.cancel()
    }

    override fun dispose() = stop()
}

private val LOG = logger<KnowledgeService>()

/**
 * Whether [event] creates, changes, deletes, moves or renames the file at [ledger] (an absolute path with `/`
 * separators), or a directory that contains it.
 */
internal fun touchesLedger(
    event: VFileEvent,
    ledger: String,
): Boolean {
    fun hits(path: String) = pathCoversLedger(path, ledger)
    if (hits(event.path)) return true
    return when (event) {
        is VFileMoveEvent -> hits(event.oldPath)
        is VFilePropertyChangeEvent -> event.isRename && event.oldPath.let(::hits)
        else -> false
    }
}

/** Whether [path] is [ledger] itself or a directory above it. */
internal fun pathCoversLedger(
    path: String,
    ledger: String,
): Boolean = path == ledger || ledger.startsWith(path.trimEnd('/') + "/")
