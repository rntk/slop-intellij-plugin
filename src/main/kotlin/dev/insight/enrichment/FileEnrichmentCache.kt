package dev.insight.enrichment

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * [EnrichmentCache] persisted as one JSON file. Loaded on first access, written by [flush] via a temp file and an
 * atomic move. Values are converted by hand so one damaged entry never discards the rest.
 */
class FileEnrichmentCache(
    private val file: Path,
) : EnrichmentCache {
    private class State {
        val texts = ConcurrentHashMap<String, String>()
    }

    // First load must publish its state before clear inspects it, or wait until the backing file is deleted.
    private val stateLock = Any()
    private val initialState = lazy(stateLock) { load() }
    private val state by initialState

    @Volatile private var dirty = false
    private val writeLock = Mutex()

    internal suspend fun preload() {
        if (!initialState.isInitialized()) withContext(Dispatchers.IO) { state }
    }

    override fun text(key: String) = state.texts[key]

    override fun putText(
        key: String,
        value: String,
    ) = synchronized(stateLock) {
        state.texts[key] = value
        dirty = true
    }

    override suspend fun flush() = writeLock.withLock { writeIfDirty() }

    /** Clears all cached entries from memory (if loaded) and deletes the backing file. */
    suspend fun clear() =
        withContext(Dispatchers.IO) {
            writeLock.withLock {
                synchronized(stateLock) {
                    Files.deleteIfExists(file)
                    if (initialState.isInitialized()) {
                        state.texts.clear()
                    }
                    dirty = false
                }
            }
        }

    private suspend fun writeIfDirty() {
        if (!dirty) return
        dirty = false
        val current = state
        val root =
            JsonObject().apply {
                addProperty("version", VERSION)
                add("texts", JsonObject().also { o -> current.texts.forEach { (k, v) -> o.addProperty(k, v) } })
            }
        try {
            val json = GSON.toJson(root)
            withContext(Dispatchers.IO) { write(json) }
        } catch (e: java.io.IOException) {
            dirty = true
            LOG.warn("Cannot write enrichment cache $file", e)
        } catch (e: Exception) {
            dirty = true
            throw e
        }
    }

    private fun write(json: String) {
        val directory = file.toAbsolutePath().parent
        Files.createDirectories(directory)
        val temp = Files.createTempFile(directory, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(temp, json, StandardCharsets.UTF_8)
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun load(): State {
        val loaded = State()
        if (!Files.isRegularFile(file)) return loaded
        try {
            val root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).asJsonObject
            if (root["version"]?.asInt != VERSION) {
                LOG.info("Ignoring enrichment cache $file with format version ${root["version"]}")
                return loaded
            }
            for ((key, value) in root.getAsJsonObject("texts")?.entrySet().orEmpty()) {
                try {
                    loaded.texts[key] = value.asString
                } catch (e: RuntimeException) {
                    LOG.debug("Skipping unreadable enrichment cache entry $key", e)
                }
            }
        } catch (e: Exception) {
            LOG.warn("Ignoring unreadable enrichment cache $file", e)
            return State()
        }
        return loaded
    }

    companion object {
        /** Bump when the file layout or the meaning of stored values changes; older files are then discarded. */
        const val VERSION = 1
        private val LOG = logger<FileEnrichmentCache>()
        private val GSON = GsonBuilder().setPrettyPrinting().create()
    }
}
