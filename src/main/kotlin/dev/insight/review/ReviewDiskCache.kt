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
import java.util.concurrent.atomic.AtomicLong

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

    /** When each loaded slot was last used; the least recently used clean unpinned slots are dropped beyond [MAX_LOADED_SLOTS]. */
    private val lastUsed = ConcurrentHashMap<String, Long>()
    private val pinnedSlots = ConcurrentHashMap<String, Int>()
    private val useClock = AtomicLong()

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
        tryWrite(category, slot, fingerprint, value)
    }

    /** Like [write], but returns false when the entry could not be written; the failure is logged. */
    private fun tryWrite(
        category: String,
        slot: String,
        fingerprint: String,
        value: JsonElement,
    ): Boolean =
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
        }.isSuccess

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
    private fun load(slot: String): Map<String, LinkedHashMap<String, String>> {
        touch(slot)
        results[slot]?.let { return it }
        marks?.let(::importLegacyMarksSafely)
        return synchronized(ioLock) {
            results.computeIfAbsent(slot, ::readResults).also { evictIdleSlots(keep = slot) }
        }
    }

    private fun touch(slot: String) {
        lastUsed[slot] = useClock.incrementAndGet()
    }

    internal fun pin(slot: String) {
        pinnedSlots.merge(slot, 1, Int::plus)
        touch(slot)
    }

    internal fun unpin(slot: String) {
        val remaining = pinnedSlots.computeIfPresent(slot) { _, count -> if (count > 1) count - 1 else null }
        if (remaining == null && results.size > MAX_LOADED_SLOTS) requestTrim()
    }

    /** Drops idle slots beyond [MAX_LOADED_SLOTS] once one becomes evictable, without waiting for another slot to load. */
    private fun requestTrim() {
        if (writeRequested != null) {
            writeRequested.trySend(Unit)
        } else {
            synchronized(ioLock) { evictIdleSlots(keep = null) }
        }
    }

    private fun isPinned(slot: String): Boolean = (pinnedSlots[slot] ?: 0) > 0

    /**
     * Drops the least recently used slots beyond [MAX_LOADED_SLOTS]; they are read again when next used. Pinned slots and
     * slots with unwritten changes stay. Runs under [ioLock], so a flush is never between taking a slot off [pendingWrites]
     * and writing it.
     */
    private fun evictIdleSlots(keep: String?) {
        var excess = results.size - MAX_LOADED_SLOTS
        if (excess <= 0) return
        for (slot in results.keys.filter { it != keep && !isPinned(it) }.sortedBy { lastUsed[it] ?: 0L }) {
            if (excess <= 0) break
            val entries = results[slot] ?: continue
            synchronized(entries) {
                if (slot !in pendingWrites && !isPinned(slot) && results.remove(slot, entries)) {
                    lastUsed.remove(slot)
                    excess--
                }
            }
        }
    }

    /**
     * Runs [block] on the slot's in-memory entries by content key, oldest first. With a background writer, an unloaded slot
     * yields null unless [save] is set; a save reads the slot if it was dropped since its preload.
     */
    internal fun <T> results(
        slot: String,
        save: Boolean = false,
        block: (Map<String, LinkedHashMap<String, String>>) -> T,
    ): T? = results(slot, save, loadMissing = save, block)

    /**
     * Runs [block] on the slot's entries off the EDT, reading the slot again if it was dropped since its preload, so a reader
     * of a slot that is never pinned does not lose its saved entries to an eviction in between.
     */
    internal suspend fun <T> read(
        slot: String,
        block: (Map<String, LinkedHashMap<String, String>>) -> T,
    ): T = withContext(Dispatchers.IO) { checkNotNull(results(slot, save = false, loadMissing = true, block)) }

    private fun <T> results(
        slot: String,
        save: Boolean,
        loadMissing: Boolean,
        block: (Map<String, LinkedHashMap<String, String>>) -> T,
    ): T? {
        while (true) {
            val entries =
                if (writeRequested == null || loadMissing) {
                    load(slot)
                } else {
                    results[slot]?.also { touch(slot) } ?: return null
                }
            var ran = false
            var value: T? = null
            synchronized(entries) {
                // A slot dropped after the lookup is read again, so no change lands in a map that is no longer cached.
                if (results[slot] === entries) {
                    value = block(entries)
                    ran = true
                    // Marked under the entries' lock, so the slot cannot be dropped before its write.
                    if (save) pendingWrites.add(slot)
                }
            }
            if (!ran) continue
            if (save) {
                if (writeRequested == null) flushResults() else writeRequested.trySend(Unit)
            }
            return value
        }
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

    /**
     * One writer takes a fresh copy of each dirty slot, then serializes it after releasing the memory lock. A slot whose
     * write fails stays dirty, so eviction keeps its only copy and the next flush retries it. Idle clean slots beyond
     * [MAX_LOADED_SLOTS] are then dropped.
     */
    private fun flushResults(retryMigration: Boolean = false) =
        synchronized(ioLock) {
            if (pendingWrites.isEmpty() && !retryMigration) return@synchronized
            if (marks?.let { !importLegacyMarksSafely(it) } != true) {
                for (slot in pendingWrites.toList()) {
                    // An edit concurrent with the copy can queue the slot again, but cannot be lost.
                    pendingWrites.remove(slot)
                    val entries = results[slot] ?: continue
                    val snapshot = synchronized(entries) { entries.mapValues { LinkedHashMap(it.value) } }
                    if (!writeResults(slot, snapshot)) pendingWrites.add(slot)
                }
            }
            evictIdleSlots(keep = null)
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
    ): Boolean =
        tryWrite(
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

    private fun file(
        category: String,
        slot: String,
    ) = directory.resolve(reviewFingerprint(category)).resolve("${reviewFingerprint(slot)}.json")

    companion object {
        // Bump when generation rules or the stored representation change.
        private const val VERSION = 2
        private const val WRITE_BATCH_MS = 100L

        /** Loaded slots kept in memory; each holds up to [ReviewCacheSession.MAX_ENTRIES] entries per kind. */
        internal const val MAX_LOADED_SLOTS = 8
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

    /** The slot the last [preload] pinned, held until [load] or [close]; guarded by [preloadLock], as preloads run off the EDT. */
    private var preloaded = ""
    private var preloadToken = 0L
    private val preloadLock = Any()

    /** Pins the slot before reading it, so it is not dropped before [load] pins it on the EDT. */
    suspend fun preload(context: Any) {
        if (disk == null) return
        val next = slotFor(context)
        var pinned = false
        var token = 0L
        val previous =
            synchronized(preloadLock) {
                val previous = preloaded
                if (previous == next) return@synchronized ""
                disk.pin(next)
                preloaded = next
                token = ++preloadToken
                pinned = true
                previous
            }
        if (previous.isNotEmpty()) disk.unpin(previous)
        try {
            disk.preload(next)
        } catch (t: Throwable) {
            if (pinned) {
                val shouldUnpin =
                    synchronized(preloadLock) {
                        if (preloadToken == token && preloaded == next) {
                            preloaded = ""
                            preloadToken++
                            true
                        } else {
                            false
                        }
                    }
                if (shouldUnpin) disk.unpin(next)
            }
            throw t
        }
    }

    fun load(context: Any) {
        val next = slotFor(context)
        if (next != slot) {
            if (slot.isNotEmpty()) disk?.unpin(slot)
            slot = next
            disk?.pin(next)
        }
        releasePreload()
        lastSaved.clear()
    }

    fun close() {
        if (slot.isNotEmpty()) {
            disk?.unpin(slot)
            slot = ""
        }
        releasePreload()
        lastSaved.clear()
    }

    private fun releasePreload() {
        val previous =
            synchronized(preloadLock) {
                preloaded.also {
                    preloaded = ""
                    preloadToken++
                }
            }
        if (previous.isNotEmpty()) disk?.unpin(previous)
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
        disk.results(slot, save = true) { results -> names.forEach { results[it]?.clear() } }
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

    /**
     * Saves the label [topics] gave [path] on top of [previous]. Only that label is merged when [previous] is what was last
     * saved; otherwise all are, which also makes the labels restored from disk the newest entries.
     */
    fun saveAssignment(
        name: String,
        previous: ReviewTopics,
        topics: ReviewTopics,
        path: String,
    ) {
        if (disk == null || slot.isEmpty()) return
        val file = topics.file(path)
        val current =
            if (file != null && lastSaved[name] === previous) {
                listOf(topicKey(file) to topics.labels.getValue(path))
            } else {
                labels(topics)
            }
        disk.results(slot, save = true) { results -> merge(results.getValue(name), current, topics.labels.size) }
        lastSaved[name] = topics
    }

    private fun labels(value: ReviewTopics) = value.files.mapNotNull { file -> value.labels[file.path]?.let { topicKey(file) to it } }

    private fun saved(name: String): Map<String, String>? {
        if (disk == null || slot.isEmpty()) return null
        return disk.results(slot) { HashMap(it.getValue(name)) }
    }

    /**
     * The [current] entries become the newest; the oldest entries of other snapshots go first once the slot is full.
     * [keep] is how many entries the current snapshot has in all, when [current] is only part of them.
     */
    private fun merge(
        saved: LinkedHashMap<String, String>,
        current: List<Pair<String, String>>,
        keep: Int = current.size,
    ) {
        current.forEach { (key, text) ->
            saved.remove(key)
            saved[key] = text
        }
        val iterator = saved.entries.iterator()
        var excess = saved.size - maxOf(MAX_ENTRIES, keep)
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
