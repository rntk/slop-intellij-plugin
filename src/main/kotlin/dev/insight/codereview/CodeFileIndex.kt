package dev.insight.codereview

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import dev.insight.model.CodeFile
import dev.insight.model.CodeLimits
import dev.insight.model.SkipReason
import dev.insight.model.SourceChunk
import dev.insight.storage.InsightPaths
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private val LOG = logger<CodeFileIndex>()

/**
 * What a load learned about a file from its text, kept across IDE restarts so a later load can skip reading a file whose
 * modification time, size and file type are unchanged. [skipped] is set for files left out by their text (minified or too
 * large); otherwise the entry holds the measurements and parts a [CodeFile] needs.
 */
internal data class CodeFileFacts(
    val path: String,
    val modified: Long,
    val length: Long,
    val fileTypeName: String,
    val skipped: SkipReason? = null,
    val fingerprint: String = "",
    val lineCount: Int = 0,
    val textLength: Int = 0,
    val utf8Size: Int = 0,
    val chunks: List<SourceChunk> = emptyList(),
)

/**
 * The [CodeFileFacts] of files by absolute path, for one set of [CodeLimits]. Loaded from [file] on first use and written
 * back by [save] when entries changed; entries not seen for [maxAgeMillis] are dropped when saving. An unreadable or
 * outdated file is treated as empty. Thread-safe.
 */
internal class CodeFileIndex(
    internal val file: Path,
    private val maxAgeMillis: Long = TimeUnit.DAYS.toMillis(30),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry(
        val facts: CodeFileFacts,
        @Volatile var seen: Long,
    )

    private val lock = Any()

    /** Serializes writes, so an older snapshot never replaces a newer one. */
    private val ioLock = Any()

    @Volatile private var lastSaved = 0L
    private var entries: HashMap<String, Entry>? = null
    private var limitsKey: String = ""
    private var dirty = false

    /** The facts of [absolutePath] when they were taken under [limits] and the file still matches them. */
    fun lookup(
        absolutePath: String,
        modified: Long,
        length: Long,
        fileTypeName: String,
        limits: CodeLimits,
    ): CodeFileFacts? {
        val entry =
            synchronized(lock) {
                val map = loaded()
                if (limitsKey != key(limits)) return null
                map[absolutePath]
            } ?: return null
        val facts = entry.facts
        if (facts.modified != modified || facts.length != length || facts.fileTypeName != fileTypeName) return null
        entry.seen = clock()
        return facts
    }

    /** Records [facts] of [absolutePath] taken under [limits]; facts of other limits are dropped. */
    fun put(
        absolutePath: String,
        facts: CodeFileFacts,
        limits: CodeLimits,
    ) {
        synchronized(lock) {
            val map = loaded()
            val key = key(limits)
            if (limitsKey != key) {
                map.clear()
                limitsKey = key
            }
            val previous = map[absolutePath]?.facts
            map[absolutePath] = Entry(facts, clock())
            if (previous != facts) dirty = true
        }
    }

    /** Forgets [absolutePath], unless it has been updated since [expected] was looked up. */
    fun remove(
        absolutePath: String,
        expected: CodeFileFacts? = null,
    ) {
        synchronized(lock) {
            val map = loaded()
            val entry = map[absolutePath] ?: return
            if (expected != null && entry.facts !== expected) return
            map.remove(absolutePath)
            dirty = true
        }
    }

    /** Writes the index when entries changed since it was read or last saved. Blocking IO; call off the EDT. */
    fun save() =
        synchronized(ioLock) {
            val (snapshot, key) =
                synchronized(lock) {
                    val map = entries ?: return
                    if (!dirty) return
                    dirty = false
                    val cutoff = clock() - maxAgeMillis
                    map.values.removeAll { it.seen < cutoff }
                    map.entries.map { it.key to it.value } to limitsKey
                }
            try {
                write(snapshot, key)
                lastSaved = clock()
            } catch (e: IOException) {
                LOG.warn("Could not save the code file index to $file", e)
                synchronized(lock) { dirty = true }
            }
        }

    /**
     * Like [save], but at most once per [minIntervalMillis], so reloads after every edit do not rewrite a large index.
     * A later load can recompute entries that were still unsaved when the project closed.
     */
    fun saveIfDue(minIntervalMillis: Long = TimeUnit.SECONDS.toMillis(30)) {
        if (lastSaved == 0L || clock() - lastSaved >= minIntervalMillis) save()
    }

    /** How many entries are held, for tests. */
    internal val size: Int get() = synchronized(lock) { loaded().size }

    private fun loaded(): HashMap<String, Entry> {
        entries?.let { return it }
        val map = HashMap<String, Entry>()
        try {
            read(map)
        } catch (_: NoSuchFileException) {
        } catch (e: IOException) {
            LOG.info("Ignoring the unreadable code file index $file", e)
            map.clear()
            limitsKey = ""
        } catch (e: RuntimeException) {
            LOG.info("Ignoring the malformed code file index $file", e)
            map.clear()
            limitsKey = ""
        }
        entries = map
        return map
    }

    private fun read(map: HashMap<String, Entry>) {
        DataInputStream(BufferedInputStream(GZIPInputStream(Files.newInputStream(file)))).use { input ->
            if (input.readInt() != MAGIC || input.readInt() != VERSION) return
            val key = input.readUTF()
            val count = input.readInt()
            val reasons = SkipReason.entries
            repeat(count) {
                val absolutePath = input.readUTF()
                val seen = input.readLong()
                val path = input.readUTF()
                val modified = input.readLong()
                val length = input.readLong()
                val fileTypeName = input.readUTF()
                val skipped = input.readByte().toInt().let { if (it < 0) null else reasons[it] }
                val facts =
                    if (skipped != null) {
                        CodeFileFacts(path, modified, length, fileTypeName, skipped)
                    } else {
                        val fingerprint = input.readUTF()
                        val lineCount = input.readInt()
                        val textLength = input.readInt()
                        val utf8Size = input.readInt()
                        val chunks =
                            List(input.readInt()) {
                                val index = input.readInt()
                                val first = input.readInt()
                                val last = input.readInt()
                                SourceChunk(index, first..last, input.readUTF())
                            }
                        CodeFileFacts(path, modified, length, fileTypeName, null, fingerprint, lineCount, textLength, utf8Size, chunks)
                    }
                map[absolutePath] = Entry(facts, seen)
            }
            limitsKey = key
        }
    }

    private fun write(
        snapshot: List<Pair<String, Entry>>,
        key: String,
    ) {
        Files.createDirectories(file.parent)
        val temp = Files.createTempFile(file.parent, file.fileName.toString(), ".tmp")
        try {
            DataOutputStream(BufferedOutputStream(GZIPOutputStream(Files.newOutputStream(temp)))).use { output ->
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                output.writeUTF(key)
                output.writeInt(snapshot.size)
                for ((absolutePath, entry) in snapshot) {
                    val facts = entry.facts
                    output.writeUTF(absolutePath)
                    output.writeLong(entry.seen)
                    output.writeUTF(facts.path)
                    output.writeLong(facts.modified)
                    output.writeLong(facts.length)
                    output.writeUTF(facts.fileTypeName)
                    output.writeByte(facts.skipped?.ordinal ?: -1)
                    if (facts.skipped == null) {
                        output.writeUTF(facts.fingerprint)
                        output.writeInt(facts.lineCount)
                        output.writeInt(facts.textLength)
                        output.writeInt(facts.utf8Size)
                        output.writeInt(facts.chunks.size)
                        for (chunk in facts.chunks) {
                            output.writeInt(chunk.index)
                            output.writeInt(chunk.lines.first)
                            output.writeInt(chunk.lines.last)
                            output.writeUTF(chunk.hash)
                        }
                    }
                }
            }
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private companion object {
        const val MAGIC = 0x43464958 // "CFIX"

        /** Raise when the layout, the fingerprint, chunking or skip rules change, so older facts are not trusted. */
        const val VERSION = 1

        fun key(limits: CodeLimits): String = limits.toString()
    }
}

/** The project's [CodeFileIndex] in its review cache folder, saved by the background loader. */
@Service(Service.Level.PROJECT)
internal class CodeFileIndexService(
    project: Project,
) {
    val index = CodeFileIndex(InsightPaths.reviewCacheDir(InsightPaths.systemDir(), project.locationHash).resolve(FILE_NAME))

    companion object {
        const val FILE_NAME = "code-files.idx"

        fun index(project: Project): CodeFileIndex = project.service<CodeFileIndexService>().index
    }
}
