package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.review.WordScope
import dev.insight.review.pathWordScopes
import dev.insight.review.reviewWordTokens

/** Exact totals from the changed lines of the snapshot patches, independent of the displayed words. */
internal data class ChangedLineCounts(
    val deleted: Int = 0,
    val added: Int = 0,
)

/**
 * Matched and net counts of changed word occurrences. Matching counts can suggest moved code but do not establish it.
 */
internal data class WordBalance(
    val removed: Int,
    val matched: Int,
    val added: Int,
) {
    val total get() = removed + matched + added

    /** The share of all removed and added words that are matched on the other side. */
    val matchedShare get() = if (total == 0) 0.0 else 2.0 * matched / (total + matched)
}

/** How often a word occurs in the removed and the added lines of the change, and the files it occurs in. */
internal data class WordChange(
    val word: String,
    val removed: Int,
    val added: Int,
    val paths: Set<String>,
) {
    val total get() = removed + added
}

/** The words of the changed lines; context lines are not counted. */
internal data class WordChanges(
    val words: List<WordChange>,
    val removedWords: Int,
    val addedWords: Int,
    /** Every changed line, including blank lines and lines without words. */
    val lines: ChangedLineCounts = ChangedLineCounts(),
    /** Matched removed and added occurrences, counted over every word rather than only the listed ones. */
    val matchedWords: Int = words.sumOf { minOf(it.removed, it.added) },
) {
    /** Splits occurrences into matched and net removed or added counts. */
    val balance get() = WordBalance(removedWords - matchedWords, matchedWords, addedWords - matchedWords)

    /**
     * Below 0.5 when a word is used more in removed lines, above 0.5 when more in added lines, relative to how many words
     * each side has; a word used on one side only always lies on that side. Smoothing keeps rare words nearer the middle
     * than frequent ones.
     */
    fun side(word: WordChange): Double {
        val added = if (addedWords == 0) 0.0 else word.added.toDouble() / addedWords
        val removed = if (removedWords == 0) 0.0 else word.removed.toDouble() / removedWords
        val smoothing = 1.0 / (removedWords + addedWords + 1)
        return (added + smoothing) / (added + removed + 2 * smoothing)
    }
}

/** Counts the words of every `-` and `+` line of the patches, keeping the most frequent [limit]. [checkCanceled] is called between files. */
internal fun wordChanges(
    files: List<ReviewFile>,
    limit: Int = 300,
    checkCanceled: () -> Unit = {},
): WordChanges {
    data class Count(
        var removed: Int = 0,
        var added: Int = 0,
        val paths: MutableSet<String> = linkedSetOf(),
    )
    val counts = hashMapOf<String, Count>()
    var removed = 0
    var added = 0
    var deletedLines = 0
    var addedLines = 0
    files.forEach { file ->
        checkCanceled()
        var inHunk = false
        file.patch.lineSequence().forEach { line ->
            when {
                line.startsWith("diff --git ") -> inHunk = false
                line.startsWith("@@") -> inHunk = true
                inHunk && (line.startsWith('-') || line.startsWith('+')) -> {
                    if (line[0] == '-') deletedLines++ else addedLines++
                    reviewWordTokens(line, startIndex = 1).forEach { word ->
                        val count = counts.getOrPut(word) { Count() }
                        if (line[0] == '-') {
                            count.removed++
                            removed++
                        } else {
                            count.added++
                            added++
                        }
                        count.paths += file.path
                    }
                }
            }
        }
    }
    val words =
        counts
            .map { (word, count) -> WordChange(word, count.removed, count.added, count.paths) }
            .sortedWith(compareByDescending<WordChange> { it.total }.thenBy { it.word })
    val matched = counts.values.sumOf { minOf(it.removed, it.added) }
    return WordChanges(words.take(limit), removed, added, ChangedLineCounts(deletedLines, addedLines), matched)
}

/**
 * Construct metrics as words for the Constructs view of Words: a construct is removed as often as declarations lost it and added as
 * often as declarations gained it. Files without declarations count by their own change. Constructs that did not change are omitted.
 */
internal fun constructChanges(changes: SemanticChanges): WordChanges {
    val words =
        Metric.entries
            .filter { it.construct }
            .mapNotNull { metric ->
                var removed = 0
                var added = 0
                val paths = linkedSetOf<String>()

                fun count(
                    path: String,
                    delta: Int,
                ) {
                    if (delta == 0) return
                    if (delta > 0) added += delta else removed -= delta
                    paths += path
                }
                changes.files.filter { it.skipped == null }.forEach { file ->
                    if (file.declarations.isEmpty()) {
                        count(file.path, file.delta(metric))
                    } else {
                        file.declarations.forEach { count(it.path, it.delta(metric)) }
                    }
                }
                WordChange(metric.label, removed, added, paths).takeIf { it.total > 0 }
            }.sortedWith(compareByDescending<WordChange> { it.total }.thenBy { it.word })
    return WordChanges(words, words.sumOf { it.removed }, words.sumOf { it.added })
}

/** Every changed file and every directory above one, after the scope of all files; a directory comes before its contents. */
internal fun wordScopes(files: List<ReviewFile>): List<WordScope> = pathWordScopes(files.map { it.path }, "All changed files")
