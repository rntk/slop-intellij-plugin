package dev.insight.review.errors

import dev.insight.codereview.CodeExclusions

/** Categories of error-handling constructs surfaced in the Errors handling view. */
enum class ErrorHandlingKind(val label: String) {
    TRY_CATCH("Try / Catch"),
    THROW_RAISE("Throw / Raise"),
    PANIC_RECOVER("Panic / Recover"),
    ERROR_CHECK("Error check"),
    RESULT_OPTION("Result / Option"),
    ASSERTION("Assertion / Guard"),
}

/** Which side of a file or diff a detected range lives on. */
enum class ErrorHandlingSide { AFTER, BEFORE }

/**
 * One PSI-detected error-handling site inside a file, using 1-based inclusive line numbers.
 */
data class ErrorHandlingRange(
    val startLine: Int,
    val endLine: Int,
    val kind: ErrorHandlingKind,
    val label: String,
    val summary: String,
    val side: ErrorHandlingSide = ErrorHandlingSide.AFTER,
    val inDiff: Boolean = false,
)

/** Error-handling analysis results for one file in review scope. */
data class FileErrorHandling(
    val path: String,
    val absolutePath: String,
    val ranges: List<ErrorHandlingRange>,
    val skippedReason: String? = null,
)

/** Aggregated error-handling report across all files in scope. */
data class ErrorHandlingReport(
    val files: List<FileErrorHandling>,
    val totalFilesScanned: Int,
    val unsupportedFiles: Int,
) {
    val filesWithErrors: List<FileErrorHandling>
        get() = files.filter { it.ranges.isNotEmpty() }

    val totalRanges: Int
        get() = files.sumOf { it.ranges.size }

    val countsByKind: Map<ErrorHandlingKind, Int>
        get() = files.flatMap { it.ranges }.groupingBy { it.kind }.eachCount()

    /** Returns a pruned report containing only matching ranges and files that still have at least one range. */
    fun filtered(
        kind: ErrorHandlingKind? = null,
        changedOnly: Boolean = false,
        ignore: ErrorHandlingIgnore = ErrorHandlingIgnore.NONE,
    ): ErrorHandlingReport {
        if (kind == null && !changedOnly && ignore.isEmpty) {
            return ErrorHandlingReport(filesWithErrors, totalFilesScanned, unsupportedFiles)
        }
        val filteredFiles = files.mapNotNull { file ->
            if (ignore.isIgnored(file.path)) return@mapNotNull null
            val matching = file.ranges.filter { range ->
                (kind == null || range.kind == kind) && (!changedOnly || range.inDiff)
            }
            if (matching.isEmpty()) null else file.copy(ranges = matching)
        }
        return ErrorHandlingReport(filteredFiles, totalFilesScanned, unsupportedFiles)
    }
}

/**
 * Gitignore-style ignore list for filtering out test files, modules, or directories from
 * [ErrorHandlingReport] and skipping them when ranking with the Decisions API.
 */
data class ErrorHandlingIgnore(val patterns: List<String>) {
    private val exclusions = CodeExclusions(patterns)

    val isEmpty: Boolean get() = exclusions.isEmpty
    val size: Int get() = patterns.size

    fun isIgnored(path: String): Boolean {
        if (exclusions.isEmpty) return false
        val normalized = path.replace('\\', '/').removePrefix("./").trimStart('/')
        return exclusions.excludes(normalized)
    }

    companion object {
        val NONE = ErrorHandlingIgnore(emptyList())

        /**
         * Parses gitignore-style patterns from [text], stripping blank lines and `#` comments.
         * Supports newline-, comma-, and semicolon-separated patterns; throws [IllegalArgumentException]
         * if any pattern is invalid.
         */
        fun parse(text: String): ErrorHandlingIgnore {
            val cleaned = text.lines()
                .filter { line ->
                    val trimmed = line.trim()
                    trimmed.isNotEmpty() && !trimmed.startsWith("#")
                }
                .joinToString("\n")
            if (cleaned.isEmpty()) return NONE
            return ErrorHandlingIgnore(CodeExclusions.parse(cleaned))
        }
    }
}

/** Lifecycle of the background error-handling scan for a review tab. */
sealed interface ErrorHandlingResult {
    data object Loading : ErrorHandlingResult
    data class Ready(val report: ErrorHandlingReport) : ErrorHandlingResult
    data class Failed(val message: String) : ErrorHandlingResult
}

/** Node in the compacted directory/file tree shown in the left column. */
sealed interface ErrorTreeNode {
    val label: String
    val rangeCount: Int
}

data class ErrorDirectoryNode(
    override val label: String,
    val fullPath: String,
    val children: List<ErrorTreeNode>,
    override val rangeCount: Int,
) : ErrorTreeNode

data class ErrorFileNode(
    val file: FileErrorHandling,
    override val label: String = file.path.substringAfterLast('/'),
) : ErrorTreeNode {
    override val rangeCount: Int get() = file.ranges.size
}

private class MutableDirNode(val name: String, val fullPath: String) {
    val subdirs = linkedMapOf<String, MutableDirNode>()
    val files = mutableListOf<FileErrorHandling>()

    fun toTreeNode(): ErrorDirectoryNode {
        val childDirs = subdirs.values.sortedBy { it.name }.map { compact(it) }
        val childFiles = files.sortedBy { it.path.substringAfterLast('/') }.map { ErrorFileNode(it) }
        val children = childDirs + childFiles
        return ErrorDirectoryNode(
            label = name,
            fullPath = fullPath,
            children = children,
            rangeCount = children.sumOf { it.rangeCount },
        )
    }

    private fun compact(node: MutableDirNode): ErrorDirectoryNode {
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
 * Builds a folder-compacted tree from [files], keeping only files that have at least one error-handling range.
 */
fun buildErrorHandlingTree(files: List<FileErrorHandling>): List<ErrorTreeNode> {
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
data class ErrorSnippet(
    val text: String,
    val firstLine: Int,
    val lastLine: Int,
    val highlightStartLine: Int,
    val highlightEndLine: Int,
)

/**
 * Extracts lines `[startLine - contextLines .. endLine + contextLines]` (1-based, clamped to file bounds) from [text].
 */
fun extractSnippet(text: String, startLine: Int, endLine: Int, contextLines: Int = 5): ErrorSnippet {
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    if (normalized.isEmpty()) {
        return ErrorSnippet("", 1, 1, 1, 1)
    }
    val rawLines = normalized.split('\n')
    val lines = if (normalized.endsWith('\n') && rawLines.lastOrNull()?.isEmpty() == true) rawLines.dropLast(1) else rawLines
    if (lines.isEmpty()) {
        return ErrorSnippet("", 1, 1, 1, 1)
    }
    val clampedStart = startLine.coerceIn(1, lines.size)
    val clampedEnd = endLine.coerceIn(clampedStart, lines.size)
    val first = (clampedStart - contextLines.coerceAtLeast(0)).coerceAtLeast(1)
    val last = (clampedEnd + contextLines.coerceAtLeast(0)).coerceAtMost(lines.size)
    val snippetText = lines.subList(first - 1, last).joinToString("\n")
    return ErrorSnippet(
        text = snippetText,
        firstLine = first,
        lastLine = last,
        highlightStartLine = clampedStart,
        highlightEndLine = clampedEnd,
    )
}
