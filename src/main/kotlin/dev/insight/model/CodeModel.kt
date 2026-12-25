package dev.insight.model

import java.io.ByteArrayOutputStream
import java.nio.charset.CharacterCodingException
import java.util.Locale
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * A source file in scope. A file over [ChunkOptions.singleChars] has [chunks]: contiguous line ranges that are summarized
 * separately. Equal while the path and text are unchanged; [stamp] and [length] let a reload reuse it unread.
 *
 * With a [CodeTextStore] the captured text is compressed into a temporary file instead of being kept on the heap, so a
 * scope of any size costs only its metadata. [text] stays synchronous: it reads the exact captured text back (unsaved
 * edits included) without consulting a potentially changed document or VFS file, and the most recently read texts are
 * kept in a small shared cache. A file `CodeFileIndex` knows unchanged on disk is loaded without reading it (see
 * [deferred]); its text is read from disk the first time it is needed.
 */
class CodeFile private constructor(
    override val path: String,
    override val absolutePath: String,
    override val fingerprint: String,
    val chunks: List<SourceChunk>,
    internal val stamp: Long,
    internal val length: Long,
    symbolCounts: dev.insight.model.RadarSymbols?,
    /** The detected `FileType.getName()` when the file was loaded, so charts parse with the IDE's type; null if unknown. */
    internal val fileTypeName: String?,
    captured: Captured,
) : ReviewSource {
    internal constructor(
        path: String,
        absolutePath: String,
        text: String,
        fingerprint: String,
        chunks: List<SourceChunk>,
        stamp: Long,
        length: Long,
        symbolCounts: dev.insight.model.RadarSymbols?,
        store: CodeTextStore?,
        fileTypeName: String? = null,
    ) : this(path, absolutePath, fingerprint, chunks, stamp, length, symbolCounts, fileTypeName, Captured.of(text, fingerprint, store))

    constructor(
        path: String,
        absolutePath: String,
        text: String,
        fingerprint: String = reviewFingerprint("code", path, text),
        chunks: List<SourceChunk> = emptyList(),
        stamp: Long = -1,
        length: Long = text.length.toLong(),
        symbolCounts: dev.insight.model.RadarSymbols? = null,
    ) : this(path, absolutePath, text, fingerprint, chunks, stamp, length, symbolCounts, store = null, fileTypeName = null)

    /** The text and its line offsets, which are dropped and recomputed together. */
    private class Content(
        val text: String,
        val lineCount: Int,
    ) {
        /** Offsets of the first character of each line. */
        val lineStarts: IntArray by lazy {
            val starts = IntArray(lineCount)
            var line = 0
            if (lineCount > 0) starts[line++] = 0
            for (i in text.indices) if (text[i] == '\n' && line < lineCount) starts[line++] = i + 1
            starts
        }
    }

    /**
     * Where the captured text lives, with the measurements taken from it: on the heap ([held]), compressed in a [blob] or in
     * [compressed] bytes, or, for a file `CodeFileIndex` knows unchanged, still on disk behind [reader].
     */
    private class Captured(
        val lineCount: Int,
        val textLength: Int,
        val utf8Size: Int,
        val held: Content? = null,
        val blob: CodeTextStore.Blob? = null,
        /** The store of [blob]; for a [reader] file the project's store, so closing it forgets the file's cached text. */
        val store: CodeTextStore? = null,
        val compressed: ByteArray? = null,
        val reader: (() -> String?)? = null,
        val onInvalidated: (() -> Unit)? = null,
    ) {
        companion object {
            fun of(
                text: String,
                fingerprint: String,
                store: CodeTextStore?,
            ): Captured {
                val lineCount = sourceLineCount(text)
                // An editor can temporarily contain an unpaired surrogate. Keep that String intact instead of
                // silently replacing a character during the UTF-8 round trip.
                val bytes =
                    try {
                        text.encodeToByteArray(throwOnInvalidSequence = true)
                    } catch (_: CharacterCodingException) {
                        null
                    }
                val utf8Size = bytes?.size ?: text.toByteArray().size
                val deflated =
                    if (store != null && bytes != null) {
                        val output = ByteArrayOutputStream()
                        DeflaterOutputStream(output).use { it.write(bytes) }
                        output.toByteArray()
                    } else {
                        null
                    }
                val blob = deflated?.let { store?.put(fingerprint, it) }
                return Captured(
                    lineCount = lineCount,
                    textLength = text.length,
                    utf8Size = utf8Size,
                    held = if (deflated == null) Content(text, lineCount) else null,
                    blob = blob,
                    store = store.takeIf { blob != null },
                    compressed = deflated.takeIf { blob == null },
                )
            }
        }
    }

    /**
     * Symbol counts for the Charts views. Loading does not parse files; `countCodeSymbols` fills them in the background
     * only while a chart needs them. Null until counted, and for languages without PSI support.
     */
    @Volatile private var symbols: dev.insight.model.RadarSymbols? = symbolCounts

    /** Whether [symbolCounts] has been computed; it stays null for an unsupported language. */
    @Volatile internal var symbolsCounted: Boolean = symbolCounts != null
        private set

    override val symbolCounts: dev.insight.model.RadarSymbols? get() = symbols

    internal fun setSymbolCounts(value: dev.insight.model.RadarSymbols?) {
        symbols = value
        symbolsCounted = true
    }

    /** Lines when the file was loaded. */
    override val lineCount: Int = captured.lineCount

    /** Characters when the file was loaded, without reading the text again. */
    val textLength: Int = captured.textLength

    override val utf8Size: Int = captured.utf8Size

    /** The text kept on the heap: without a store, or when the text cannot round-trip through UTF-8. */
    private val held: Content? = captured.held

    /** Where the compressed text was written; null when it is [held], [compressed], or read by [reader]. */
    private val blob: CodeTextStore.Blob? = captured.blob
    private val store: CodeTextStore? = captured.store
    private val cacheKey = TextCache.Key(store)

    /** The compressed text on the heap when the store could not write it. */
    private val compressed: ByteArray? = captured.compressed

    /** Reads the text from disk for a file whose text was not read when it was loaded; see [deferred]. */
    private val reader: (() -> String?)? = captured.reader
    private val onInvalidated = captured.onInvalidated

    /** A deferred read could no longer recover the indexed text. Reloads must read the file afresh. */
    @Volatile internal var invalidated: Boolean = false
        private set

    private fun content(cache: Boolean = true): Content {
        held?.let { return it }
        checkAvailable()
        TEXT_CACHE.get(cacheKey)?.let { return it }
        val fresh =
            reader?.let(::readDeferred) ?: run {
                val bytes = blob?.let { checkNotNull(store).read(it) } ?: checkNotNull(compressed)
                val inflated = InflaterInputStream(bytes.inputStream()).use { it.readAllBytes() }
                Content(inflated.decodeToString(throwOnInvalidSequence = true), lineCount)
            }
        checkAvailable()
        if (cache) TEXT_CACHE.put(cacheKey, fresh)
        return fresh
    }

    /** Only the indexed text can be used with this file's measurements and parts. */
    private fun readDeferred(read: () -> String?): Content {
        val text = read()
        if (text == null || reviewFingerprint("code", path, text) != fingerprint) {
            invalidated = true
            onInvalidated?.invoke()
            unavailable()
        }
        return Content(text, lineCount)
    }

    private fun checkAvailable() {
        if (invalidated) unavailable()
    }

    private fun unavailable(): Nothing =
        throw IllegalStateException("$path changed or became unavailable. Reload the code review to use it.")

    override val text: String get() = content().text

    /** The text for a pass over many files: an uncached text is read without entering the shared cache, so a whole-scope scan does not evict the texts the review views use. */
    internal val scanText: String get() = content(cache = false).text

    override val textNeedsMaterialization: Boolean get() = held == null

    /** Drops this file's cached text, as the shared cache does when it is full. */
    @org.jetbrains.annotations.TestOnly
    internal fun dropText() {
        TEXT_CACHE.remove(cacheKey)
    }

    /** Whether the text lives in a [CodeTextStore] rather than on the heap. */
    internal val spilled: Boolean get() = blob != null

    /** Whether the text was not read when the file was loaded and is read from disk on first use. */
    internal val deferred: Boolean get() = reader != null

    /** Offsets of the first character of each line of the current [text]. */
    internal val lineStarts: IntArray get() = content().lineStarts

    /** The text of the 1-based lines in [range], clamped to the file, without the final line separator. */
    fun lines(range: IntRange): String {
        val content = content()
        val lineCount = content.lineCount
        if (lineCount == 0) return ""
        val text = content.text
        val first = range.first.coerceIn(1, lineCount)
        val last = range.last.coerceIn(1, lineCount)
        if (last < first) return ""
        val starts = content.lineStarts
        val end = if (last < lineCount) starts[last] - 1 else text.length.let { if (text.endsWith('\n')) it - 1 else it }
        return text.substring(starts[first - 1], end)
    }

    override val facts: List<String> get() =
        listOfNotNull(
            "${count(lineCount)} ${if (lineCount == 1) "line" else "lines"}",
            chunks.takeIf { it.isNotEmpty() }?.let { "${count(it.size)} parts" },
        )

    override fun equals(other: Any?): Boolean = other is CodeFile && other.path == path && other.fingerprint == fingerprint

    override fun hashCode(): Int = 31 * path.hashCode() + fingerprint.hashCode()

    // Swing tree renderers call toString before applying their custom label.
    override fun toString(): String = path.substringAfterLast('/')

    /**
     * The most recently read texts of spilled files, bounded by an estimate of their heap size. Unlike a soft reference per
     * file, a pass over a large scope cannot fill the heap with texts the GC would clear only under pressure.
     */
    private class TextCache(
        private val budgetBytes: Long,
    ) {
        // Cache each capture independently so another snapshot cannot mask an unavailable file.
        class Key(
            val store: CodeTextStore?,
        )

        private val entries = LinkedHashMap<Key, Content>(64, 0.75f, true)
        private var bytes = 0L

        @Synchronized fun get(key: Key): Content? = entries[key]

        @Synchronized fun put(
            key: Key,
            content: Content,
        ) {
            entries.put(key, content)?.let { bytes -= weight(it) }
            bytes += weight(content)
            val oldest = entries.entries.iterator()
            while (bytes > budgetBytes && entries.size > 1 && oldest.hasNext()) {
                val entry = oldest.next()
                if (entry.value === content) continue
                bytes -= weight(entry.value)
                oldest.remove()
            }
        }

        @Synchronized fun remove(key: Key) {
            entries.remove(key)?.let { bytes -= weight(it) }
        }

        /** Drops every entry whose file reads from [store]. */
        @Synchronized fun removeAll(store: CodeTextStore) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key.store === store) {
                    bytes -= weight(entry.value)
                    iterator.remove()
                }
            }
        }

        @Synchronized fun size(): Int = entries.size

        /** UTF-16 characters plus one line offset per line. */
        private fun weight(content: Content): Long = 2L * content.text.length + 4L * content.lineCount
    }

    internal companion object {
        /**
         * A file `CodeFileIndex` knows unchanged since it was last read: its measurements and parts come from the index, and
         * [read] reads the text from disk, with LF line separators, the first time it is needed. [store] is the project's
         * store, whose closing forgets the cached text.
         */
        fun deferred(
            path: String,
            absolutePath: String,
            fingerprint: String,
            chunks: List<SourceChunk>,
            stamp: Long,
            length: Long,
            fileTypeName: String?,
            lineCount: Int,
            textLength: Int,
            utf8Size: Int,
            store: CodeTextStore?,
            onInvalidated: (() -> Unit)? = null,
            read: () -> String?,
        ): CodeFile =
            CodeFile(
                path,
                absolutePath,
                fingerprint,
                chunks,
                stamp,
                length,
                null,
                fileTypeName,
                Captured(lineCount, textLength, utf8Size, store = store, reader = read, onInvalidated = onInvalidated),
            )

        private val TEXT_CACHE = TextCache(budgetBytes = (Runtime.getRuntime().maxMemory() / 128).coerceIn(8L shl 20, 32L shl 20))

        /** Drops the cached text of every file stored in [store], which is closing; the cache is shared by all projects. */
        fun forgetCachedCodeText(store: CodeTextStore) = TEXT_CACHE.removeAll(store)

        /** How many texts the shared cache holds, for tests. */
        @org.jetbrains.annotations.TestOnly
        fun cachedTextCount(): Int = TEXT_CACHE.size()
    }
}

enum class SkipReason(
    val label: String,
) {
    BINARY("binary"),
    TOO_LARGE("too large"),
    MINIFIED("minified"),
    GENERATED("generated"),
    UNREADABLE("unreadable"),
}

data class SkippedFile(
    val path: String,
    val reason: SkipReason,
)

/**
 * A start directory, or with [entry] an entry file whose dependencies make up the scope. [path] is project-relative, "" for
 * the project root. [excludes] are [CodeExclusions] patterns of files and folders left out; the start itself is never left out.
 */
data class CodeScope(
    val path: String,
    val absolutePath: String,
    val entry: Boolean = false,
    val excludes: List<String> = emptyList(),
    internal val filePaths: List<String>? = null,
    internal val label: String? = null,
) {
    val displayName: String get() =
        when {
            filePaths != null -> label ?: if (filePaths.size == 1) filePaths.single() else "${filePaths.size} files"
            entry -> "$path and its dependencies"
            else -> path.ifEmpty { "Project root" }
        }
    internal val exclusions: CodeExclusions by lazy { CodeExclusions(excludes, if (entry) "" else path) }
}

/**
 * A scope has no file-count or total-size cap. [maxFileChars] still leaves out single files too large to review.
 */
data class CodeLimits(
    val maxFileChars: Int = 2_000_000,
    val chunk: ChunkOptions = ChunkOptions(),
)

/**
 * Fast filesystem listing of a [scope] before file contents are read: [paths] are all project-relative file paths
 * in scope in path order.
 */
data class CodeScopeListing(
    val scope: CodeScope,
    val paths: List<String>,
    val ignoredCount: Int = 0,
    val excludedCount: Int = 0,
    val limits: CodeLimits = CodeLimits(),
    /** Absolute VFS paths for watching dependencies across content roots. */
    internal val dependencyPaths: Set<String> = emptySet(),
) {
    val baseFolder: String by lazy { if (scope.entry) commonFolder(paths + scope.path) else scope.path }
    val totalFiles: Int get() = paths.size
}

/**
 * The files of one scope in project-relative path order. [skipped] lists files that were left out. [ignoredCount] counts
 * VCS-ignored files and folders that were pruned (their contents are not counted); [excludedCount] likewise counts the files
 * and folders that matched the scope's exclude patterns.
 */
data class CodeSnapshot(
    val scope: CodeScope,
    val files: List<CodeFile>,
    val skipped: List<SkippedFile> = emptyList(),
    val ignoredCount: Int = 0,
    val limits: CodeLimits = CodeLimits(),
    val excludedCount: Int = 0,
) {
    val byPath: Map<String, CodeFile> by lazy { files.associateBy { it.path } }

    /** The folder paths are shown below: the start directory, or for an entry file the deepest folder holding every file. */
    val baseFolder: String by lazy { if (scope.entry) commonFolder(files.map { it.path } + scope.path) else scope.path }
    val totalChars: Long by lazy { files.sumOf { it.textLength.toLong() } }
    val totalLines: Long by lazy { files.sumOf { it.lineCount.toLong() } }

    /** Files split into parts. */
    val chunkedFiles: Int by lazy { files.count { it.chunks.isNotEmpty() } }
    val partCount: Int by lazy { files.sumOf { it.chunks.size } }

    companion object {
        fun empty(scope: CodeScope = CodeScope("", "")) = CodeSnapshot(scope, emptyList())
    }
}

private fun count(value: Int): String = String.format(Locale.US, "%,d", value)

/** The deepest folder that holds every path, "" when they share none. */
internal fun commonFolder(paths: List<String>): String {
    if (paths.isEmpty()) return ""
    var prefix = paths.first().substringBeforeLast('/', "")
    for (path in paths) {
        while (prefix.isNotEmpty() && path != prefix && !path.startsWith("$prefix/")) prefix = prefix.substringBeforeLast('/', "")
        if (prefix.isEmpty()) break
    }
    return prefix
}
