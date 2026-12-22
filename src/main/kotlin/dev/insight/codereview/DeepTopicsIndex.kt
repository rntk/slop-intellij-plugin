package dev.insight.codereview

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.AsyncFileListener
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.NewVirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiManager
import dev.insight.review.OUTLINE_CONTAINER_KINDS
import dev.insight.review.ReviewDiskCache
import dev.insight.storage.InsightPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

private val LOG = logger<DeepTopicsIndex>()

/** One classified Deep topics atom as saved for its file: matched again by name and kind, and by [hash] for freshness. */
internal data class DeepTopicEntry(
    val qualifiedName: String,
    val kind: String?,
    val hash: String,
    val topic: String,
    val reason: String? = null,
    val line: Int = 1,
)

/** The saved atoms of one file; [filePath] is the scope path the atoms were extracted with. */
internal data class DeepTopicFileEntries(
    val filePath: String,
    val entries: List<DeepTopicEntry>,
) {
    // Evicted with the saved entries on clear, reclassification, and project close.
    @Volatile var cachedLenses: CachedDeepTopicLenses? = null
}

/** Hash of the atom's own code, independent of the scope path it was classified under. */
internal fun deepTopicHash(unit: DeepTopicSource): String = unit.indexHash

/** A current atom and its saved entry; [stale] when the atom's code changed since it was classified. */
internal data class DeepTopicMatch(
    val unit: DeepTopicSource,
    val entry: DeepTopicEntry,
    val stale: Boolean,
)

/**
 * Pairs current [units] with saved [entries]. Unchanged atoms match by hash first; the rest match a remaining entry with
 * the same name and kind, nearest by line, and are stale. Each entry matches at most one atom.
 */
internal fun matchDeepTopics(
    units: List<DeepTopicSource>,
    entries: List<DeepTopicEntry>,
): List<DeepTopicMatch> {
    if (entries.isEmpty()) return emptyList()
    val byHash = entries.indices.groupBy { entries[it].hash to entries[it].qualifiedName }.mapValues { ArrayDeque(it.value) }
    val used = BooleanArray(entries.size)
    val fresh =
        units.associateWith { unit ->
            byHash[deepTopicHash(unit) to unit.qualifiedName]?.removeFirstOrNull()?.let {
                used[it] = true
                entries[it]
            }
        }
    val remaining =
        entries
            .filterIndexed { index, _ -> !used[index] }
            .groupBy { it.qualifiedName to it.kind }
            .mapValues { it.value.toMutableList() }
    return units.mapNotNull { unit ->
        fresh[unit]?.let { return@mapNotNull DeepTopicMatch(unit, it, stale = false) }
        val candidates = remaining[unit.qualifiedName to unit.indexKind] ?: return@mapNotNull null
        val index = candidates.indices.minByOrNull { abs(candidates[it].line - unit.firstLine) } ?: return@mapNotNull null
        DeepTopicMatch(unit, candidates.removeAt(index), stale = true)
    }
}

/** Loads, mutations, and persistence use the same monitor as the project store's clear and flush. */
internal class DeepTopicsIndexCore(
    private val load: (String) -> DeepTopicFileEntries?,
    private val save: (String, DeepTopicFileEntries?) -> Unit,
    /** Files kept in memory. Bound it only when [load] returns every value [save] was given, including unwritten ones. */
    private val maxFiles: Int = Int.MAX_VALUE,
) {
    /** Recently used files, least recent first; an evicted file is loaded again on demand. */
    private val files =
        object : LinkedHashMap<String, DeepTopicFileEntries>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DeepTopicFileEntries>) = size > maxFiles
        }
    private val misses = LinkedHashSet<String>()

    @Volatile
    var generation: Long = 0
        private set

    @Synchronized
    fun entries(absolutePath: String): DeepTopicFileEntries? {
        files[absolutePath]?.let { return it }
        if (absolutePath in misses) return null
        val value = load(absolutePath)?.takeIf { it.entries.isNotEmpty() }
        remember(absolutePath, value)
        return value
    }

    fun restore(units: List<DeepTopicSource>): Map<String, DeepTopicEntry> =
        units
            .groupBy { it.absolutePath }
            .flatMap { (absolutePath, fileUnits) ->
                matchDeepTopics(fileUnits, entries(absolutePath)?.entries.orEmpty()).filterNot { it.stale }.map { it.unit.path to it.entry }
            }.toMap()

    /** Applies a background mutation only to the generation its view started with. */
    @Synchronized
    fun mutate(
        expectedGeneration: Long,
        change: () -> Set<String>,
    ): Set<String> = if (generation == expectedGeneration) change() else emptySet()

    /** Saves an answer and prunes entries for declarations missing from a complete file snapshot. */
    @Synchronized
    fun put(
        unit: DeepTopicSource,
        topic: String,
        reason: String?,
        fileUnits: List<DeepTopicSource> = emptyList(),
        pruneMissing: Boolean = false,
    ): Boolean {
        val key = unit.absolutePath
        val before = entries(key)?.entries.orEmpty()
        val candidates = listOf(unit) + fileUnits.filter { it.absolutePath == key && it.path != unit.path }
        val matches = matchDeepTopics(candidates, before)
        val matched = matches.firstOrNull { it.unit === unit }?.entry
        val previousReason = matched?.reason.takeIf { matched?.topic == topic && matched.hash == deepTopicHash(unit) }
        val retained =
            if (!pruneMissing) {
                before
            } else {
                val matchedEntries = Collections.newSetFromMap(IdentityHashMap<DeepTopicEntry, Boolean>())
                matches.mapTo(matchedEntries) { it.entry }
                // Explicit targets can include declarations omitted by the whole-file outline, such as properties.
                before.filter { it in matchedEntries || it.kind !in OUTLINED_KINDS }
            }
        val after =
            retained.filterNot { it === matched } +
                DeepTopicEntry(
                    unit.qualifiedName,
                    unit.indexKind,
                    deepTopicHash(unit),
                    topic,
                    reason ?: previousReason,
                    unit.firstLine,
                )
        return update(key, unit.filePath, before, after)
    }

    /** Forgets entries for the requested targets, matching their file's declarations once. */
    @Synchronized
    fun remove(
        units: List<DeepTopicSource>,
        wholeFiles: Set<String> = emptySet(),
        fileUnits: (String) -> List<DeepTopicSource> = { emptyList() },
    ): Set<String> {
        val changed =
            wholeFiles.filterTo(mutableSetOf()) { path ->
                val before = entries(path) ?: return@filterTo false
                update(path, before.filePath, before.entries, emptyList())
            }
        for ((path, selected) in units.groupBy { it.absolutePath }) {
            if (path in wholeFiles) continue
            val before = entries(path) ?: continue
            val selectedPaths = selected.mapTo(HashSet()) { it.path }
            val candidates = selected + fileUnits(path).filter { it.path !in selectedPaths }
            val removed = Collections.newSetFromMap(IdentityHashMap<DeepTopicEntry, Boolean>())
            for (match in matchDeepTopics(candidates, before.entries)) {
                if (match.unit.path in selectedPaths) removed += match.entry
            }
            if (update(path, before.filePath, before.entries, before.entries.filterNot { it in removed })) changed += path
        }
        return changed
    }

    @Synchronized
    fun forget() {
        generation++
        files.clear()
        misses.clear()
    }

    private fun update(
        path: String,
        filePath: String,
        before: List<DeepTopicEntry>,
        entries: List<DeepTopicEntry>,
    ): Boolean {
        val after = entries.sortedWith(compareBy({ it.line }, { it.qualifiedName }))
        if (after == before) return false
        val value = after.takeIf { it.isNotEmpty() }?.let { DeepTopicFileEntries(filePath, it) }
        remember(path, value)
        save(path, value)
        return true
    }

    private fun remember(
        path: String,
        value: DeepTopicFileEntries?,
    ) {
        if (value != null) {
            misses.remove(path)
            files[path] = value
        } else {
            files.remove(path)
            misses.add(path)
            if (misses.size > MAX_MISSES) misses.remove(misses.first())
        }
    }

    private companion object {
        const val MAX_MISSES = 512
        val OUTLINED_KINDS = ((DEEP_TOPIC_CALLABLE_KINDS + OUTLINE_CONTAINER_KINDS).map { it.name } + UNKNOWN_GAP_KIND).toHashSet()
    }
}

internal fun deepTopicEntriesToJson(value: DeepTopicFileEntries): JsonElement =
    JsonObject().apply {
        addProperty("filePath", value.filePath)
        add(
            "entries",
            JsonArray().apply {
                for (entry in value.entries) {
                    add(
                        JsonObject().apply {
                            addProperty("name", entry.qualifiedName)
                            entry.kind?.let { addProperty("kind", it) }
                            addProperty("hash", entry.hash)
                            addProperty("topic", entry.topic)
                            entry.reason?.let { addProperty("reason", it) }
                            addProperty("line", entry.line)
                        },
                    )
                }
            },
        )
    }

internal fun deepTopicEntriesFromJson(json: JsonElement?): DeepTopicFileEntries? =
    runCatching {
        val root = json?.takeIf { it.isJsonObject }?.asJsonObject ?: return null

        fun JsonObject.string(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString
        val entries =
            root
                .getAsJsonArray("entries")
                ?.mapNotNull { element ->
                    val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    DeepTopicEntry(
                        qualifiedName = item.string("name") ?: return@mapNotNull null,
                        kind = item.string("kind"),
                        hash = item.string("hash") ?: return@mapNotNull null,
                        topic = item.string("topic")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null,
                        reason = item.string("reason"),
                        line = item.get("line")?.takeIf { it.isJsonPrimitive }?.asInt ?: 1,
                    )
                }.orEmpty()
        DeepTopicFileEntries(root.string("filePath").orEmpty(), entries)
    }.getOrNull()

/**
 * Project store of classified Deep topics, so a file's topics outlive the view that classified them and show in its
 * editor. Saved under its own `deep-topics` cache directory, one file per source file, and cleared via
 * [DeepTopicsStorageContributor].
 */
@Service(Service.Level.PROJECT)
internal class DeepTopicsIndex(
    private val project: Project,
    private val scope: CoroutineScope,
) {
    private val disk = ReviewDiskCache(InsightPaths.deepTopicsDir(InsightPaths.systemDir(), project.locationHash))
    private val dirty = HashMap<String, DeepTopicFileEntries?>()
    private val writeRequested = Channel<Unit>(Channel.CONFLATED)
    private val clearListeners = CopyOnWriteArrayList<() -> Unit>()

    val core =
        DeepTopicsIndexCore(
            load = { path -> if (path in dirty) dirty[path] else deepTopicEntriesFromJson(disk.read(CATEGORY, path, FORMAT)) },
            save = { path, value ->
                dirty[path] = value
                writeRequested.trySend(Unit)
            },
            // Loads read unwritten saves from dirty, which flush clears only after the write.
            maxFiles = MAX_CACHED_FILES,
        )

    init {
        VirtualFileManager.getInstance().addAsyncFileListener(
            scope,
            AsyncFileListener { events ->
                val removed = HashSet<String>()

                // Descendants that have had topics saved are already known to the persistent VFS.
                fun collect(
                    file: VirtualFile,
                    oldPath: String,
                ) {
                    ProgressManager.checkCanceled()
                    if (!file.isDirectory) {
                        removed += oldPath
                    } else if (file is NewVirtualFile) {
                        for (child in file.iterInDbChildren()) collect(child, "$oldPath/${child.name}")
                    }
                }
                for (event in events) {
                    val file = event.file?.takeIf { it.isInLocalFileSystem } ?: continue
                    val oldPath =
                        when (event) {
                            is VFileDeleteEvent -> event.path
                            is VFileMoveEvent -> event.oldPath
                            is VFilePropertyChangeEvent -> if (event.isRename) event.oldPath else continue
                            else -> continue
                        }
                    collect(file, oldPath)
                }
                if (removed.isEmpty()) {
                    null
                } else {
                    object : AsyncFileListener.ChangeApplier {
                        override fun afterVfsChange() {
                            scope.launch(Dispatchers.IO) { core.remove(emptyList(), wholeFiles = removed) }
                        }
                    }
                }
            },
        )
        scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                for (request in writeRequested) {
                    delay(WRITE_BATCH_MS)
                    flush()
                }
            } finally {
                flush()
            }
        }
    }

    fun requestEditorRefresh(paths: Set<String>) {
        if (paths.isNotEmpty()) scope.launch { refreshEditors(paths) }
    }

    fun addClearListener(listener: () -> Unit): () -> Unit {
        clearListeners += listener
        return { clearListeners -= listener }
    }

    /**
     * Clears all saved Deep topics in memory and on disk, notifies open views on the EDT before deleting, and restarts
     * Code Vision in open editors so labels disappear immediately.
     */
    suspend fun clear() {
        if (!project.isDisposed) {
            withContext(Dispatchers.EDT) {
                if (project.isDisposed) return@withContext
                for (listener in clearListeners) {
                    try {
                        listener()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        LOG.warn("Could not notify Deep topics clear listener", e)
                    }
                }
            }
        }
        withContext(Dispatchers.IO) {
            disk.serialized {
                synchronized(core) {
                    disk.clear()
                    dirty.clear()
                    core.forget()
                }
            }
        }
        refreshEditors(paths = null)
    }

    internal fun flush() =
        disk.serialized {
            val pending = synchronized(core) { dirty.toMap() }
            for ((path, value) in pending) {
                if (value == null) {
                    disk.delete(CATEGORY, path)
                } else {
                    disk.write(CATEGORY, path, FORMAT, deepTopicEntriesToJson(value))
                }
                synchronized(core) {
                    if (dirty[path] === value) dirty.remove(path)
                }
            }
        }

    /** Recomputes the code vision of open editors showing [paths], or all open editors when [paths] is `null`. */
    private suspend fun refreshEditors(paths: Set<String>?) {
        if ((paths != null && paths.isEmpty()) || project.isDisposed) return
        try {
            val open =
                FileEditorManager.getInstance(project).openFiles.let { files ->
                    if (paths == null) files.toList() else files.filter { it.path in paths }
                }
            if (open.isEmpty()) return
            val psiFiles = readAction { open.filter { it.isValid }.mapNotNull { PsiManager.getInstance(project).findFile(it) } }
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed) psiFiles.forEach { DaemonCodeAnalyzer.getInstance(project).restart(it) }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LOG.warn("Could not refresh Deep topics in open editors", e)
        }
    }

    companion object {
        private const val CATEGORY = "deep-topics"

        /** Bump when [DeepTopicEntry] or [deepTopicHash] change. */
        private const val FORMAT = "1"
        private const val WRITE_BATCH_MS = 300L

        /** Files whose topics stay in memory; enough for the views of a large scope, without holding a whole project. */
        private const val MAX_CACHED_FILES = 2_048

        fun getInstance(project: Project): DeepTopicsIndex = project.service()
    }
}
