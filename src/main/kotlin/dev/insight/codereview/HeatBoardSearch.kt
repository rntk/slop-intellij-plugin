package dev.insight.codereview

import com.intellij.psi.codeStyle.NameUtil
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val RESULT_LIMIT = 50
private const val PREVIEW_LENGTH = 56
private val identifier = Regex("[\\p{L}\\p{N}_$]+")

private enum class Rank {
    EXACT_FILE,
    EXACT_SYMBOL,
    PARTIAL_NAME,
    LITERAL_CODE,
    FUZZY_NAME,
    FUZZY_CODE,
}

/** Searches the rendered snapshots, including lines outside the scored blocks. */
internal suspend fun searchHeatBoard(
    files: List<HeatFile>,
    query: String,
): List<HeatBoardHit> {
    val pattern = query.trim()
    if (pattern.isEmpty()) return files.take(RESULT_LIMIT).map { HeatBoardHit(it, it.filePath.substringAfterLast('/')) }

    val context = currentCoroutineContext()
    val pathPattern = pattern.replace('\\', '/')
    val nameMatcher = NameUtil.buildMatcher("*$pattern").build()
    val pathMatcher = NameUtil.buildMatcher("*$pathPattern").build()
    val fuzzyCode = pattern.length >= 3 && identifier.matches(pattern)
    val hits = Rank.entries.associateWith { mutableListOf<HeatBoardHit>() }

    fun add(
        rank: Rank,
        hit: () -> HeatBoardHit,
    ) {
        val bucket = hits.getValue(rank)
        if (bucket.size < RESULT_LIMIT) bucket += hit()
    }

    for (file in files) {
        context.ensureActive()
        val name = file.filePath.substringAfterLast('/')
        val rank =
            when {
                name.equals(pathPattern, true) || file.filePath.equals(pathPattern, true) || file.absolutePath.equals(pathPattern, true) ->
                    Rank.EXACT_FILE
                file.filePath.contains(pathPattern, true) -> Rank.PARTIAL_NAME
                pathMatcher.matches(name) || pathMatcher.matches(file.filePath) -> Rank.FUZZY_NAME
                else -> null
            }
        if (rank != null) add(rank) { HeatBoardHit(file, name) }
        for (block in file.blocks) {
            if (block.kind == null) continue
            val qualified = block.name.substringBefore(" (lines ")
            val simple = qualified.substringAfterLast('.')
            val symbolRank =
                when {
                    simple.equals(pattern, true) || qualified.equals(pattern, true) -> Rank.EXACT_SYMBOL
                    block.name.contains(pattern, true) -> Rank.PARTIAL_NAME
                    nameMatcher.matches(simple) || nameMatcher.matches(qualified) -> Rank.FUZZY_NAME
                    else -> continue
                }
            add(symbolRank) { HeatBoardHit(file, block.name, block.lines.first) }
        }
    }

    if (hits.getValue(Rank.EXACT_FILE).size + hits.getValue(Rank.EXACT_SYMBOL).size + hits.getValue(Rank.PARTIAL_NAME).size <
        RESULT_LIMIT
    ) {
        for (file in files) {
            context.ensureActive()
            val text =
                try {
                    file.text
                } catch (_: IllegalStateException) {
                    continue
                }
            for ((index, line) in text.splitToSequence('\n').withIndex()) {
                if (index % 64 == 0) context.ensureActive()
                val literal = line.indexOf(pattern, ignoreCase = true)
                if (literal >= 0) {
                    add(Rank.LITERAL_CODE) { HeatBoardHit(file, preview(line, literal), index + 1, literal) }
                    if (hits.getValue(Rank.LITERAL_CODE).size == RESULT_LIMIT) break
                } else if (fuzzyCode && hits.getValue(Rank.FUZZY_CODE).size < RESULT_LIMIT) {
                    val token = identifier.findAll(line).firstOrNull { nameMatcher.matches(it.value) } ?: continue
                    val column = token.range.first
                    add(Rank.FUZZY_CODE) { HeatBoardHit(file, preview(line, column), index + 1, column) }
                }
            }
            if (hits.getValue(Rank.LITERAL_CODE).size == RESULT_LIMIT) break
        }
    }
    return Rank.entries
        .asSequence()
        .flatMap { hits.getValue(it).asSequence() }
        .take(RESULT_LIMIT)
        .toList()
}

private fun preview(
    line: String,
    column: Int,
): String {
    val start = (column - PREVIEW_LENGTH / 3).coerceIn(0, (line.length - PREVIEW_LENGTH).coerceAtLeast(0))
    val end = minOf(start + PREVIEW_LENGTH, line.length)
    val text = line.substring(start, end).trim().replace('\t', ' ')
    return (if (start > 0) "…" else "") + text + if (end < line.length) "…" else ""
}
