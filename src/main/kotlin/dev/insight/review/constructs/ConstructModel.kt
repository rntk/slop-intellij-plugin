package dev.insight.review.constructs

import dev.insight.codereview.CodeExclusions

/** Top-level groups of [ConstructKind]s; the view lets users pick whole groups or single kinds. */
enum class ConstructCategory(
    val label: String,
) {
    ERROR_HANDLING("Error handling"),
    CONTROL_FLOW("Control flow"),
    RESOURCES("Resources"),
    CONCURRENCY("Concurrency"),
    COMMENTS("Comments"),
    STYLING("Styling"),
    ;

    val kinds: List<ConstructKind> get() = ConstructKind.entries.filter { it.category == this }
}

/**
 * Syntax constructs surfaced in the Constructs view, each in one [ConstructCategory]. Detection is PSI-only and
 * language-specific; a language may support only some kinds.
 */
enum class ConstructKind(
    val label: String,
    val category: ConstructCategory,
) {
    TRY_CATCH("Try / Catch", ConstructCategory.ERROR_HANDLING),
    THROW_RAISE("Throw / Raise", ConstructCategory.ERROR_HANDLING),
    PANIC_RECOVER("Panic / Recover", ConstructCategory.ERROR_HANDLING),
    ERROR_CHECK("Error check", ConstructCategory.ERROR_HANDLING),
    RESULT_OPTION("Result / Option", ConstructCategory.ERROR_HANDLING),
    ASSERTION("Assertion / Guard", ConstructCategory.ERROR_HANDLING),
    FALLBACK("Fallback", ConstructCategory.ERROR_HANDLING),

    CONDITION("Condition", ConstructCategory.CONTROL_FLOW),
    SWITCH("Switch / Match", ConstructCategory.CONTROL_FLOW),
    LOOP("Loop", ConstructCategory.CONTROL_FLOW),
    RETURN("Return", ConstructCategory.CONTROL_FLOW),
    JUMP("Break / Continue", ConstructCategory.CONTROL_FLOW),

    RESOURCE_SCOPE("Resource scope", ConstructCategory.RESOURCES),

    ASYNC_AWAIT("Async / Await", ConstructCategory.CONCURRENCY),
    SPAWN_LOCK("Spawn / Lock", ConstructCategory.CONCURRENCY),

    COMMENT("Comment", ConstructCategory.COMMENTS),
    DOC_COMMENT("Doc comment", ConstructCategory.COMMENTS),

    IMPORTANT("!important", ConstructCategory.STYLING),
    STACKING("Stacking / z-index", ConstructCategory.STYLING),
    CUSTOM_PROPERTY("Custom property", ConstructCategory.STYLING),
    ID_SELECTOR("ID selector", ConstructCategory.STYLING),
    VENDOR_PREFIX("Vendor prefix", ConstructCategory.STYLING),
    ANIMATION("Animation / Transition", ConstructCategory.STYLING),
    ;

    companion object {
        /** Kinds selected by default: the error-handling category, the original focus of the view. */
        val DEFAULT_SELECTION: Set<ConstructKind> = ConstructCategory.ERROR_HANDLING.kinds.toSet()
    }
}

/** Which side of a file or diff a detected range lives on. */
enum class ConstructSide { AFTER, BEFORE }

/**
 * One PSI-detected construct occurrence inside a file, using 1-based inclusive line numbers.
 */
data class ConstructRange(
    val startLine: Int,
    val endLine: Int,
    val kind: ConstructKind,
    val label: String,
    val summary: String,
    val side: ConstructSide = ConstructSide.AFTER,
    val inDiff: Boolean = false,
)

/** Error-handling analysis results for one file in review scope. */
data class FileConstructs(
    val path: String,
    val absolutePath: String,
    val ranges: List<ConstructRange>,
    val skippedReason: String? = null,
)

/** Aggregated constructs report across all files in scope. */
data class ConstructReport(
    val files: List<FileConstructs>,
    val totalFilesScanned: Int,
    val unsupportedFiles: Int,
) {
    val filesWithConstructs: List<FileConstructs>
        get() = files.filter { it.ranges.isNotEmpty() }

    val totalRanges: Int
        get() = files.sumOf { it.ranges.size }

    val countsByKind: Map<ConstructKind, Int>
        get() = files.flatMap { it.ranges }.groupingBy { it.kind }.eachCount()

    /**
     * Returns a pruned report containing only matching ranges and files that still have at least one range.
     * A null [kinds] keeps every kind; an empty set keeps none. [sourceText] gives a file side's text for a
     * [search] that looks in the source.
     */
    fun filtered(
        kinds: Set<ConstructKind>? = null,
        changedOnly: Boolean = false,
        ignore: ConstructIgnore = ConstructIgnore.NONE,
        search: ConstructSearch = ConstructSearch.NONE,
        sourceText: (path: String, side: ConstructSide) -> String? = { _, _ -> null },
    ): ConstructReport {
        if (kinds == null && !changedOnly && ignore.isEmpty && search.isEmpty) {
            return ConstructReport(filesWithConstructs, totalFilesScanned, unsupportedFiles)
        }
        val filteredFiles =
            files.mapNotNull { file ->
                if (ignore.isIgnored(file.path)) return@mapNotNull null
                val lines = HashMap<ConstructSide, List<String>?>()

                fun sourceLines(side: ConstructSide) =
                    if (search.needsSource) lines.getOrPut(side) { searchSourceLines(sourceText(file.path, side)) } else null
                val matching =
                    file.ranges.filter { range ->
                        (kinds == null || range.kind in kinds) &&
                            (!changedOnly || range.inDiff) &&
                            search.matches(file, range, sourceLines(range.side))
                    }
                if (matching.isEmpty()) null else file.copy(ranges = matching)
            }
        return ConstructReport(filteredFiles, totalFilesScanned, unsupportedFiles)
    }
}

/**
 * Gitignore-style ignore list for filtering out test files, modules, or directories from
 * [ConstructReport] and skipping them when ranking with the Decisions API.
 */
data class ConstructIgnore(
    val patterns: List<String>,
) {
    private val exclusions = CodeExclusions(patterns)

    val isEmpty: Boolean get() = exclusions.isEmpty
    val size: Int get() = patterns.size

    fun isIgnored(path: String): Boolean {
        if (exclusions.isEmpty) return false
        val normalized = path.replace('\\', '/').removePrefix("./").trimStart('/')
        return exclusions.excludes(normalized)
    }

    companion object {
        val NONE = ConstructIgnore(emptyList())

        /**
         * Parses gitignore-style patterns from [text], stripping blank lines and `#` comments.
         * Supports newline-, comma-, and semicolon-separated patterns; throws [IllegalArgumentException]
         * if any pattern is invalid.
         */
        fun parse(text: String): ConstructIgnore {
            val cleaned =
                text
                    .lines()
                    .filter { line ->
                        val trimmed = line.trim()
                        trimmed.isNotEmpty() && !trimmed.startsWith("#")
                    }.joinToString("\n")
            if (cleaned.isEmpty()) return NONE
            return ConstructIgnore(CodeExclusions.parse(cleaned))
        }
    }
}

/** Lifecycle of the background constructs scan for a review. */
sealed interface ConstructResult {
    data object Loading : ConstructResult

    data class Ready(
        val report: ConstructReport,
    ) : ConstructResult

    data class Failed(
        val message: String,
    ) : ConstructResult
}

/** Node in the compacted directory/file tree shown in the left column. */
sealed interface ConstructTreeNode {
    val label: String
    val rangeCount: Int
}

data class ConstructDirectoryNode(
    override val label: String,
    val fullPath: String,
    val children: List<ConstructTreeNode>,
    override val rangeCount: Int,
) : ConstructTreeNode

data class ConstructFileNode(
    val file: FileConstructs,
    override val label: String = file.path.substringAfterLast('/'),
) : ConstructTreeNode {
    override val rangeCount: Int get() = file.ranges.size
}

private class MutableDirNode(
    val name: String,
    val fullPath: String,
) {
    val subdirs = linkedMapOf<String, MutableDirNode>()
    val files = mutableListOf<FileConstructs>()

    fun toTreeNode(): ConstructDirectoryNode {
        val childDirs = subdirs.values.sortedBy { it.name }.map { compact(it) }
        val childFiles = files.sortedBy { it.path.substringAfterLast('/') }.map { ConstructFileNode(it) }
        val children = childDirs + childFiles
        return ConstructDirectoryNode(
            label = name,
            fullPath = fullPath,
            children = children,
            rangeCount = children.sumOf { it.rangeCount },
        )
    }

    private fun compact(node: MutableDirNode): ConstructDirectoryNode {
        var current = node
        val names = mutableListOf(current.name)
        while (current.files.isEmpty() && current.subdirs.size == 1) {
            current = current.subdirs.values.single()
            names += current.name
        }
        val built = current.toTreeNode()
        return built.copy(label = names.joinToString("/"))
    }
}

/**
 * Builds a folder-compacted tree from [files], keeping only files that have at least one construct range.
 */
fun buildConstructTree(files: List<FileConstructs>): List<ConstructTreeNode> {
    val nonEmpty = files.filter { it.ranges.isNotEmpty() }.sortedBy { it.path }
    if (nonEmpty.isEmpty()) return emptyList()
    val root = MutableDirNode("", "")
    for (file in nonEmpty) {
        val parts = file.path.split('/').filter { it.isNotEmpty() }
        if (parts.size <= 1) {
            root.files += file
            continue
        }
        var current = root
        val acc = mutableListOf<String>()
        for (segment in parts.dropLast(1)) {
            acc += segment
            current = current.subdirs.getOrPut(segment) { MutableDirNode(segment, acc.joinToString("/")) }
        }
        current.files += file
    }
    return root.toTreeNode().children
}

/** Extracted source snippet around a highlighted 1-based inclusive line range. */
data class ConstructSnippet(
    val text: String,
    val firstLine: Int,
    val lastLine: Int,
    val highlightStartLine: Int,
    val highlightEndLine: Int,
)

/**
 * Extracts lines `[startLine - contextLines .. endLine + contextLines]` (1-based, clamped to file bounds) from [text].
 */
fun extractSnippet(
    text: String,
    startLine: Int,
    endLine: Int,
    contextLines: Int = 5,
): ConstructSnippet {
    val normalized = if (text.indexOf('\r') >= 0) text.replace("\r\n", "\n").replace('\r', '\n') else text
    if (normalized.isEmpty()) {
        return ConstructSnippet("", 1, 1, 1, 1)
    }
    val context = contextLines.coerceAtLeast(0)
    // Callers run this once per construct site, so scan only up to the last line the snippet can reach instead of
    // splitting the whole file. A trailing newline does not start an extra line.
    val wantedLast = (maxOf(startLine, endLine, 1).toLong() + context).coerceAtMost(Int.MAX_VALUE - 1L).toInt()
    val lineStarts = ArrayList<Int>()
    lineStarts += 0
    var pos = 0
    while (lineStarts.size <= wantedLast) {
        val newline = normalized.indexOf('\n', pos)
        if (newline < 0 || newline + 1 == normalized.length) break
        pos = newline + 1
        lineStarts += pos
    }
    // If the scan stopped early, every line the snippet can reach is below lineCount, so the clamping is unchanged.
    val lineCount = lineStarts.size
    val clampedStart = startLine.coerceIn(1, lineCount)
    val clampedEnd = endLine.coerceIn(clampedStart, lineCount)
    val first = (clampedStart - context).coerceAtLeast(1)
    val last = (clampedEnd.toLong() + context).coerceAtMost(lineCount.toLong()).toInt()
    val endOffset =
        when {
            last < lineCount -> lineStarts[last] - 1
            normalized.endsWith('\n') -> normalized.length - 1
            else -> normalized.length
        }
    val snippetText = normalized.substring(lineStarts[first - 1], endOffset)
    return ConstructSnippet(
        text = snippetText,
        firstLine = first,
        lastLine = last,
        highlightStartLine = clampedStart,
        highlightEndLine = clampedEnd,
    )
}
