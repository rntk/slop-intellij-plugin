package dev.insight.review

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import dev.insight.storage.InsightPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.charset.CharacterCodingException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap

private val LOG = logger<ReviewDiskCache>()

/**
 * Generated review results keyed by evidence. A damaged or unwritable cache never prevents a review. The cache is regenerable:
 * review marks live in [ReviewedMarkStore], and the marks older versions kept here are imported once by [importLegacyMarks]
 * before a slot is loaded or the cache is cleared.
 */
class ReviewDiskCache internal constructor(
    internal val directory: Path,
    scope: CoroutineScope?,
    private val marks: ReviewedMarkStore? = null,
) {
    constructor(directory: Path) : this(directory, null)

    /** Results per slot, shared by every tab of the scope so one tab's save never drops another's entries. */
    private val results = ConcurrentHashMap<String, Map<String, LinkedHashMap<String, String>>>()
    private val pendingWrites = ConcurrentHashMap.newKeySet<String>()

    /** Orders slot loads, flushes and the legacy import against [clear], so none of them sees or writes back a cleared slot. */
    private val ioLock = Any()
    private val writeRequested = scope?.let { Channel<Unit>(Channel.CONFLATED) }

    /** Runs [block] ordered against [clear], for stores that write their own entries to this cache. */
    internal fun <T> serialized(block: () -> T): T = synchronized(ioLock, block)

    init {
        if (scope != null && writeRequested != null) {
            scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try {
                    for (request in writeRequested) {
                        delay(WRITE_BATCH_MS)
                        flushResults(retryMigration = true)
                    }
                } finally {
                    // Project disposal can cancel the worker during the batching delay.
                    flushResults()
                }
            }
        }
    }

    fun read(
        category: String,
        slot: String,
        fingerprint: String,
    ): JsonElement? =
        runCatching {
            val root = readJsonObject(file(category, slot)) ?: return@runCatching null
            if (root["version"] == JsonPrimitive(VERSION) && root["fingerprint"] == JsonPrimitive(fingerprint)) root["value"] else null
        }.onFailure {
            rethrowCancellation(it)
            if (it is NoSuchFileException) {
                LOG.debug(
                    "No cached review at $category/$slot",
                )
            } else {
                LOG.warn("Could not read cached review $category/$slot", it)
            }
        }.getOrNull()

    fun write(
        category: String,
        slot: String,
        fingerprint: String,
        value: JsonElement,
    ) {
        runCatching {
            writeAtomically(
                file(category, slot),
                JsonObject().apply {
                    addProperty("version", VERSION)
                    addProperty("fingerprint", fingerprint)
                    add("value", value)
                },
            )
        }.onFailure {
            rethrowCancellation(it)
            LOG.warn("Could not write cached review $category/$slot", it)
        }
    }

    internal fun delete(
        category: String,
        slot: String,
    ) {
        runCatching {
            val target = file(category, slot)
            Files.deleteIfExists(target)
            deleteIfEmpty(target.parent)
            deleteIfEmpty(directory)
        }.onFailure {
            rethrowCancellation(it)
            LOG.warn("Could not delete cached review $category/$slot", it)
        }
    }

    private fun deleteIfEmpty(dir: Path?) {
        if (dir == null || !Files.isDirectory(dir, NOFOLLOW_LINKS)) return
        val empty = Files.list(dir).use { it.findFirst().isEmpty }
        if (empty) Files.deleteIfExists(dir)
    }

    internal fun isLoaded(slot: String): Boolean = writeRequested == null || results.containsKey(slot)

    internal suspend fun preload(slot: String) {
        if (!isLoaded(slot)) withContext(Dispatchers.IO) { load(slot) }
    }

    /** Imports legacy marks first, so a later save of the slot cannot be the only copy of them. */
    private fun load(slot: String): Map<String, LinkedHashMap<String, String>> =
        results[slot] ?: run {
            marks?.let(::importLegacyMarksSafely)
            synchronized(ioLock) { results.computeIfAbsent(slot, ::readResults) }
        }

    /** Runs [block] on the slot's in-memory entries by content key, oldest first. */
    internal fun <T> results(
        slot: String,
        save: Boolean = false,
        block: (Map<String, LinkedHashMap<String, String>>) -> T,
    ): T? {
        val entries = if (writeRequested == null) load(slot) else results[slot]
        if (entries == null) {
            check(!save) { "Review cache slot must be loaded before saving" }
            return null
        }
        val value = synchronized(entries) { block(entries) }
        if (save) {
            pendingWrites.add(slot)
            if (writeRequested == null) flushResults() else writeRequested.trySend(Unit)
        }
        return value
    }

    private fun readResults(slot: String): Map<String, LinkedHashMap<String, String>> {
        val saved = read(RESULTS, slot, slot)?.takeIf { it.isJsonObject }?.asJsonObject
        return RESULT_KINDS.associateWith { name ->
            LinkedHashMap<String, String>().apply {
                saved?.get(name)?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (key, value) ->
                    if (value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotBlank()) put(key, value.asString)
                }
            }
        }
    }

    /** One writer takes a fresh copy of each dirty slot, then serializes it after releasing the memory lock. */
    private fun flushResults(retryMigration: Boolean = false) =
        synchronized(ioLock) {
            if (pendingWrites.isEmpty() && !retryMigration) return@synchronized
            if (marks?.let { !importLegacyMarksSafely(it) } == true) return@synchronized
            for (slot in pendingWrites.toList()) {
                // An edit concurrent with the copy can queue the slot again, but cannot be lost.
                pendingWrites.remove(slot)
                val entries = results[slot] ?: continue
                val snapshot = synchronized(entries) { entries.mapValues { LinkedHashMap(it.value) } }
                writeResults(slot, snapshot)
            }
        }

    /**
     * Deletes every generated result from memory and disk. Legacy review marks are imported into the project's
     * [ReviewedMarkStore] first; if that import fails, nothing is deleted. Loaded slots stay loaded, so open tabs can save.
     */
    @Throws(IOException::class)
    fun clear() =
        synchronized(ioLock) {
            marks?.let(::importLegacyMarks)
            pendingWrites.clear()
            for (entries in results.values) synchronized(entries) { entries.values.forEach { it.clear() } }
            clearDirectory(directory)
        }

    /**
     * Imports the review marks older versions kept in the results files into [store], once per store and by scope
     * fingerprint. Files whose content cannot be parsed are skipped. Throws [IOException] if a candidate cannot be read;
     * the import is then retried by the next call.
     */
    @Throws(IOException::class)
    internal fun importLegacyMarks(store: ReviewedMarkStore) {
        if (store.isLegacyImported) return
        try {
            synchronized(ioLock) {
                if (store.isLegacyImported) return
                val legacy = readLegacyMarks()
                store.importLegacyMarks(legacy)
                // A slot loaded before a failed import may have missed the legacy section on disk.
                for ((slot, entries) in results) {
                    val keys = legacy[reviewFingerprint(slot)] ?: continue
                    synchronized(entries) { keys.forEach { entries.getValue(LEGACY_REVIEWED)[it] = LEGACY_MARKED_TEXT } }
                }
            }
        } catch (e: UncheckedIOException) {
            throw e.cause ?: e
        }
    }

    private fun importLegacyMarksSafely(store: ReviewedMarkStore): Boolean =
        try {
            importLegacyMarks(store)
            true
        } catch (e: IOException) {
            LOG.warn("Could not import legacy review marks from $directory", e)
            false
        }

    internal fun requestLegacyImport(store: ReviewedMarkStore) {
        if (store.isLegacyImported) return
        if (writeRequested != null && marks === store) {
            writeRequested.trySend(Unit)
        } else {
            importLegacyMarksSafely(store)
        }
    }

    private fun readLegacyMarks(): Map<String, Set<String>> {
        val resultsDirectory = directory.resolve(reviewFingerprint(RESULTS))
        val attributes =
            try {
                Files.readAttributes(resultsDirectory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return emptyMap()
            }
        if (attributes.isSymbolicLink) return emptyMap()
        if (!attributes.isDirectory) throw IOException("Expected a review results directory at $resultsDirectory")
        val files =
            Files.list(resultsDirectory).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".json") }.toList()
            }
        return files
            .mapNotNull { file ->
                if (!Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) return@mapNotNull null
                // Damaged content will not heal on a retry and only the regenerable cache can overwrite it, so skip it rather
                // than block every save and clear. I/O failures still propagate and the import is retried.
                val root =
                    try {
                        readJsonObject(file)
                    } catch (e: CharacterCodingException) {
                        LOG.warn("Skipping undecodable legacy review results at $file", e)
                        return@mapNotNull null
                    } ?: run {
                        LOG.warn("Skipping unparseable legacy review results at $file")
                        return@mapNotNull null
                    }
                if (root["version"] != JsonPrimitive(VERSION)) return@mapNotNull null
                val slot = (root["fingerprint"] as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: return@mapNotNull null
                val reviewed = (root["value"] as? JsonObject)?.get(LEGACY_REVIEWED) as? JsonObject ?: return@mapNotNull null
                val keys = reviewed.entrySet().filter { (_, value) -> value == LEGACY_MARKED }.mapTo(LinkedHashSet()) { it.key }
                // The store keys a scope by the fingerprint that also names its results file.
                if (keys.isEmpty()) null else reviewFingerprint(slot) to keys
            }.toMap()
    }

    private fun writeResults(
        slot: String,
        entries: Map<String, LinkedHashMap<String, String>>,
    ) {
        write(
            RESULTS,
            slot,
            slot,
            JsonObject().apply {
                entries.forEach { (name, texts) ->
                    if (name != LEGACY_REVIEWED || texts.isNotEmpty()) {
                        add(name, JsonObject().apply { texts.forEach { (key, text) -> addProperty(key, text) } })
                    }
                }
            },
        )
    }

    private fun file(
        category: String,
        slot: String,
    ) = directory.resolve(reviewFingerprint(category)).resolve("${reviewFingerprint(slot)}.json")

    companion object {
        // Bump when generation rules or the stored representation change.
        private const val VERSION = 2
        private const val WRITE_BATCH_MS = 100L
        const val DIRECTORY = InsightPaths.REVIEW_CACHE
        private const val RESULTS = "results"
        internal const val SUMMARIES = "summaries"
        internal const val TOPICS = "topics"
        internal const val FILLED = "filled"
        internal const val GROUPING = "grouping"
        internal const val GROUPING_FILLED = "grouping_filled"
        internal const val ATOMS = "atoms"

        /**
         * Where older versions kept review marks. Saves keep the section until [clear], so the marks survive until the
         * IDE has saved the workspace state they were imported into.
         */
        internal const val LEGACY_REVIEWED = "reviewed"
        private const val LEGACY_MARKED_TEXT = "true"
        private val LEGACY_MARKED = JsonPrimitive(LEGACY_MARKED_TEXT)

        internal fun legacyKeys(entries: Map<String, String>): Set<String> = entries.filterValues { it == LEGACY_MARKED_TEXT }.keys

        private val RESULT_KINDS = listOf(SUMMARIES, TOPICS, FILLED, GROUPING, GROUPING_FILLED, ATOMS, LEGACY_REVIEWED)

        fun forProject(project: Project): ReviewDiskCache = project.service<ProjectReviewDiskCache>().cache

        /**
         * Deletes a review cache directory without importing marks: one of a closed project, whose workspace state is not
         * loaded, or a legacy project-local one, which never held marks the plugin reads. A symbolic link is removed
         * without touching its target, and links inside are never followed.
         */
        @Throws(IOException::class)
        fun clearDirectory(directory: Path) {
            if (Files.isSymbolicLink(directory)) {
                Files.deleteIfExists(directory)
                return
            }
            if (Files.notExists(directory, NOFOLLOW_LINKS)) return
            try {
                Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            } catch (e: UncheckedIOException) {
                throw e.cause ?: e
            }
        }

        private fun readJsonObject(file: Path): JsonObject? =
            try {
                JsonParser.parseString(Files.readString(file)) as? JsonObject
            } catch (_: JsonParseException) {
                null
            }

        private fun writeAtomically(
            file: Path,
            value: JsonObject,
        ) {
            Files.createDirectories(file.parent)
            val temp = Files.createTempFile(file.parent, "review-", ".tmp")
            try {
                Files.writeString(temp, reviewJson.toJson(value))
                try {
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: AtomicMoveNotSupportedException) {
                    LOG.debug("Atomic move not supported; falling back to a plain move", e)
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }
}

@Service(Service.Level.PROJECT)
internal class ProjectReviewDiskCache(
    project: Project,
    scope: CoroutineScope,
) {
    val cache =
        ReviewDiskCache(
            InsightPaths.reviewCacheDir(InsightPaths.systemDir(), project.locationHash),
            scope,
            project.service<ReviewedMarkStore>(),
        )
}

/**
 * The saved results of one review scope, merged across snapshots. Every entry is keyed by its evidence, never by the whole
 * snapshot: a summary by its node key, which covers the files and parts beneath the node, and a topic by its file's path and
 * fingerprint. A changed file therefore misses only its own entries and those of the folders, groups and topics above it.
 */
internal class ReviewCacheSession(
    private val disk: ReviewDiskCache?,
    private val mode: String,
) {
    private var slot = ""

    /** The values last merged per kind; immutable, so an unchanged one is not encoded and merged again on every save. */
    private val lastSaved = HashMap<String, Any>()

    /** Hashed cache keys by their inputs; a run saves the same files and nodes many times. */
    private val keys = HashMap<String, String>()

    // The null stands for the removed per-tab file scope; it keeps the slot format, so earlier saved results are still found.
    private fun slotFor(context: Any) = reviewJson.toJson(listOf(mode, null, context))

    fun isLoaded(context: Any): Boolean = disk == null || disk.isLoaded(slotFor(context))

    suspend fun preload(context: Any) {
        disk?.preload(slotFor(context))
    }

    fun load(context: Any) {
        slot = slotFor(context)
        lastSaved.clear()
    }

    /** Fills nodes without text from saved entries with the same key. A parent is restored only with all its children. */
    fun restoreSummaries(
        name: String,
        current: ReviewSummaries,
    ): ReviewSummaries {
        val saved = saved(name) ?: return current
        val restored =
            current.tree.summarizable
                .filter { current.text(it.id) == null && it.key.isNotEmpty() }
                .mapNotNull { node -> saved[summaryKey(node.key)]?.let(Summary::decode)?.let { node.id to it } }
                .toMap(HashMap())
        // Pre-order reversed visits children first, so a dropped child also drops every ancestor restored above it.
        for (node in current.tree.nodes.asReversed()) {
            if (node.id in restored && node.children.any { it !in restored && current.text(it) == null }) restored.remove(node.id)
        }
        if (restored.isEmpty()) return current
        thisLogger().debug("Restored ${restored.size} of ${current.tree.summarizable.size} $name from the review cache")
        return ReviewSummaries(
            current.tree,
            current.tree.nodes
                .mapNotNull { node -> current.summary(node.id)?.let { node.id to it } }
                .toMap() + restored,
            current.cachedIds + restored.keys,
        )
    }

    fun restoreReviewed(
        current: ReviewedFiles,
        sources: List<ReviewSource>,
        marks: ReviewedMarkStore?,
    ) {
        if (marks != null) disk?.requestLegacyImport(marks)
        val legacy =
            if (marks != null && !marks.isLegacyImported) {
                ReviewDiskCache.legacyKeys(saved(ReviewDiskCache.LEGACY_REVIEWED).orEmpty())
            } else {
                emptySet()
            }
        current.restore(sources, marks?.keys(slot, legacy) ?: current.keys)
    }

    /** Apply only this operation so stale tabs cannot discard or resurrect unrelated marks. */
    fun saveReviewed(
        keys: List<String>,
        reviewed: Boolean,
        marks: ReviewedMarkStore?,
    ) {
        if (slot.isNotEmpty()) marks?.set(slot, keys, reviewed, mergeLegacy = disk != null)
    }

    fun restoreTopics(
        current: ReviewTopics,
        name: String = ReviewDiskCache.TOPICS,
    ): ReviewTopics {
        val saved = saved(name) ?: return current
        var restored = current
        for (file in current.files) {
            if (file.path in restored.labels) continue
            val label = saved[topicKey(file)]?.let(::normalizeTopic) ?: continue
            restored =
                runCatching { restored.assign(file.path, label) }
                    .onFailure {
                        rethrowCancellation(it)
                        LOG.debug("Saved topic for ${file.path} no longer applies", it)
                    }.getOrDefault(restored)
        }
        return restored
    }

    fun restoreGrouping(current: ReviewTopics): ReviewTopics = restoreTopics(current, ReviewDiskCache.GROUPING)

    /** Regenerate: drops the kinds' entries of every snapshot, since parents elsewhere were condensed from the old texts. */
    fun forget(vararg names: String) {
        if (disk == null || slot.isEmpty()) return
        names.forEach(lastSaved::remove)
        disk.results(slot) { results -> names.forEach { results[it]?.clear() } }
    }

    fun save(
        summaries: ReviewSummaries,
        topics: ReviewTopics,
        filled: ReviewSummaries,
        grouping: ReviewTopics = ReviewTopics(emptyList()),
        groupingFilled: ReviewSummaries = ReviewSummaries(ReviewSummaryTree(emptyList())),
    ) {
        if (disk == null || slot.isEmpty()) return

        fun texts(value: ReviewSummaries) =
            value.tree.nodes.mapNotNull { node ->
                value.summary(node.id)?.takeIf { node.key.isNotEmpty() }?.let {
                    summaryKey(node.key) to
                        it.encode()
                }
            }

        fun labels(value: ReviewTopics) = value.files.mapNotNull { file -> value.labels[file.path]?.let { topicKey(file) to it } }
        val changed =
            listOf(
                ReviewDiskCache.SUMMARIES to summaries,
                ReviewDiskCache.TOPICS to topics,
                ReviewDiskCache.FILLED to filled,
                ReviewDiskCache.GROUPING to grouping,
                ReviewDiskCache.GROUPING_FILLED to groupingFilled,
            ).filter { (name, value) -> lastSaved[name] !== value }
        if (changed.isEmpty()) return
        disk.results(slot, save = true) { results ->
            for ((name, value) in changed) {
                merge(results.getValue(name), if (value is ReviewTopics) labels(value) else texts(value as ReviewSummaries))
                lastSaved[name] = value
            }
        }
    }

    private fun saved(name: String): Map<String, String>? {
        if (disk == null || slot.isEmpty()) return null
        return disk.results(slot) { HashMap(it.getValue(name)) }
    }

    /** The current entries become the newest; the oldest entries of other snapshots go first once the slot is full. */
    private fun merge(
        saved: LinkedHashMap<String, String>,
        current: List<Pair<String, String>>,
    ) {
        current.forEach { (key, text) ->
            saved.remove(key)
            saved[key] = text
        }
        val iterator = saved.entries.iterator()
        var excess = saved.size - maxOf(MAX_ENTRIES, current.size)
        while (excess-- > 0) {
            iterator.next()
            iterator.remove()
        }
    }

    private fun topicKey(file: ReviewSource) =
        keys.getOrPut("topic\u0000${file.path}\u0000${file.fingerprint}") { reviewFingerprint("topic", file.path, file.fingerprint) }

    // Prompt and grounding rules changed. Invalidate generated prose without discarding topics or review marks.
    private fun summaryKey(evidenceKey: String) =
        keys.getOrPut("summary\u0000$evidenceKey") { reviewFingerprint("summary-rules-3", evidenceKey) }

    companion object {
        /** Per kind and slot; enough for several snapshots of a large scope, while keeping each save small. */
        const val MAX_ENTRIES = 4_000
    }
}

private fun rethrowCancellation(e: Throwable) {
    if (e is kotlinx.coroutines.CancellationException || e is com.intellij.openapi.progress.ProcessCanceledException) throw e
}
