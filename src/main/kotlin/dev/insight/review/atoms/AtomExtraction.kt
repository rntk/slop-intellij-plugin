package dev.insight.review.atoms

import dev.insight.codereview.CodeFile
import dev.insight.diff.ReviewFile
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.walkHunks
import dev.insight.review.findSourceGaps
import dev.insight.review.isTrivialSourceLine

/** Limits of atom extraction. */
data class AtomExtractOptions(
    /** Atoms longer than this are split into consecutive parts, so one summary never covers a whole large file. */
    val maxAtomLines: Int = 200,
    /** Lines outside declarations become an atom only with at least this many significant lines. */
    val minRestLines: Int = 1,
)

/** A declaration of one source file, PSI-free. */
data class AtomDeclaration(
    val qualifiedName: String,
    /** The declaration kind's name, such as `function`; null when unknown. */
    val kind: String?,
    /** 1-based, inclusive. */
    val lines: IntRange,
)

/**
 * A source file with its leaf declarations; [declarations] is null when no language support could parse the file, and
 * the file is then summarized in line-count chunks.
 */
data class AtomSourceFile(
    val path: String,
    val text: String,
    val declarations: List<AtomDeclaration>?,
    val containerHeaderLines: Set<Int> = emptySet(),
    /** The file [text] was read from; its atoms then read their text from it instead of keeping a copy. */
    val source: CodeFile? = null,
)

/**
 * One atom per independent change block of each hunk in file then patch order; large blocks are split into parts.
 * Blank patches yield nothing.
 */
fun diffAtoms(
    files: List<ReviewFile>,
    options: AtomExtractOptions = AtomExtractOptions(),
): List<ReviewAtom> =
    files.flatMap { file ->
        val source = AtomTextSource.of(file)
        walkHunks(file).flatMap { hunkAtoms(it, options, source) }
    }

private fun hunkAtoms(
    hunk: WalkHunk,
    options: AtomExtractOptions,
    source: AtomTextSource?,
): List<ReviewAtom> {
    val lines = evidenceLines(hunk.patch)
    if (lines.all { it.isBlank() }) return emptyList()
    val label = hunk.section.ifEmpty { if (hunk.wholeFile) hunk.path.substringAfterLast('/') else "Hunk ${hunk.index}" }
    val blockRanges = if (hunk.wholeFile) listOf(lines.indices) else independentBlockRanges(lines)
    val chunkSize = options.maxAtomLines.coerceAtLeast(1)
    return blockRanges.flatMapIndexed { blockIndex, blockRange ->
        val blockLines = lines.subList(blockRange.first, blockRange.last + 1)
        val blockStartRow = hunk.patchRow + blockRange.first
        val blockId = if (blockRanges.size == 1) hunk.id else "${hunk.id}.${blockIndex + 1}"
        val blockChanged =
            blockLines.filterIndexed { index, line -> !(blockIndex == 0 && index == 0 && !hunk.wholeFile) && isChangedPatchRow(line) }
        val trivial = blockChanged.isNotEmpty() && blockChanged.all { trivialLine(it.drop(1)) }
        val parts = blockLines.chunked(chunkSize)
        parts.mapIndexed { part, slice ->
            val first = blockStartRow + part * chunkSize
            val sliceChanged =
                slice.filterIndexed { index, line ->
                    !(blockIndex == 0 && part == 0 && index == 0 && !hunk.wholeFile) && isChangedPatchRow(line)
                }
            ReviewAtom(
                id = if (parts.size == 1) blockId else "$blockId.${part + 1}",
                path = hunk.path,
                kind = AtomKind.HUNK,
                label = if (parts.size == 1) label else "$label (part ${part + 1} of ${parts.size})",
                rows = first until first + slice.size,
                text = slice.joinToString("\n"),
                header = hunk.header,
                weight = sliceChanged.size,
                trivial = trivial,
                source = source,
            )
        }
    }
}

/**
 * Splits a hunk's lines (with `@@` header at index 0) into contiguous ranges, one per contiguous run of changed rows,
 * dividing shared context lines at the midpoint between adjacent runs. Returns the whole hunk when there are at most one
 * changed run.
 */
private fun independentBlockRanges(lines: List<String>): List<IntRange> {
    val runs = mutableListOf<IntRange>()
    var runStart = -1
    var runEnd = -1
    for (index in 1 until lines.size) {
        val line = lines[index]
        if (isChangedPatchRow(line)) {
            if (runStart < 0) runStart = index
            runEnd = index
        } else if (runStart >= 0 && line.startsWith("\\")) {
            // Keep "\ No newline at end of file" markers attached to the change run.
            runEnd = index
        } else if (runStart >= 0) {
            runs += runStart..runEnd
            runStart = -1
        }
    }
    if (runStart >= 0) runs += runStart..runEnd
    if (runs.size <= 1) return listOf(lines.indices)

    val ranges = ArrayList<IntRange>(runs.size)
    var start = 0
    for (i in 0 until runs.lastIndex) {
        val mid = (runs[i].last + runs[i + 1].first) / 2
        ranges += start..mid
        start = mid + 1
    }
    ranges += start..lines.lastIndex
    return ranges
}

/**
 * The rows of evidence [text] as atoms number them: CRLF normalized and one trailing newline ignored. Extraction, the
 * summary cache, and chat prompts all split this way so cached and prompted rows match the extracted atoms.
 */
internal fun evidenceLines(text: String): List<String> = text.replace("\r\n", "\n").removeSuffix("\n").split('\n')

/** Hunk bodies hold no file headers, so every leading `+` or `-` marks a changed row. */
internal fun isChangedPatchRow(line: String) = line.startsWith("+") || line.startsWith("-")

/**
 * One atom per declaration of each file, plus significant lines outside them as [AtomKind.REST] atoms; a file without
 * declarations becomes [AtomKind.FILE] chunks. Overlapping declarations keep the first; blank files yield nothing.
 */
fun sourceAtoms(
    files: List<AtomSourceFile>,
    options: AtomExtractOptions = AtomExtractOptions(),
): List<ReviewAtom> = files.flatMap { sourceFileAtoms(it, options) }

private fun sourceFileAtoms(
    file: AtomSourceFile,
    options: AtomExtractOptions,
): List<ReviewAtom> {
    if (file.text.isBlank()) return emptyList()
    val lines = evidenceLines(file.text)
    val source = file.source?.let { AtomTextSource.of(it, file.text) }
    val name = file.path.substringAfterLast('/')
    val usedIds = HashSet<String>()

    fun atom(
        base: String,
        kind: AtomKind,
        label: String,
        range: IntRange,
    ): List<ReviewAtom> {
        val chunks = range.chunked(options.maxAtomLines.coerceAtLeast(1))
        return chunks.map { chunk ->
            val rows = chunk.first()..chunk.last()
            var id = if (chunks.size == 1) base else "$base.${rows.first}"
            var copy = 2
            while (!usedIds.add(id)) id = "$base #${copy++}"
            val text = lines.subList(rows.first - 1, rows.last).joinToString("\n")
            ReviewAtom(
                id = id,
                path = file.path,
                kind = kind,
                label = if (chunks.size == 1) label else "$label (lines ${rows.first}-${rows.last})",
                rows = rows,
                text = text,
                weight = lines.subList(rows.first - 1, rows.last).count { it.isNotBlank() },
                trivial = lines.subList(rows.first - 1, rows.last).all { isTrivialSourceLine(it, file.path) },
                source = source,
            )
        }
    }

    val declarations =
        file.declarations
            .orEmpty()
            .map { it.copy(lines = it.lines.first.coerceIn(1, lines.size)..it.lines.last.coerceIn(1, lines.size)) }
            .filter { !it.lines.isEmpty() }
            .sortedWith(compareBy({ it.lines.first }, { -it.lines.last }))
    if (declarations.isEmpty()) return atom(file.path, AtomKind.FILE, name, 1..lines.size)

    val kept = mutableListOf<AtomDeclaration>()
    for (declaration in declarations) {
        if (kept.lastOrNull()?.let { declaration.lines.first <= it.lines.last } == true) continue
        kept += declaration
    }
    val gapRanges =
        findSourceGaps(
            lines,
            kept.map { it.lines },
            ignoredLines = file.containerHeaderLines,
            minSignificantLines = options.minRestLines,
            maxLines = options.maxAtomLines,
            sourcePath = file.path,
        )
    val result = mutableListOf<ReviewAtom>()
    var gapIndex = 0
    for (declaration in kept) {
        while (gapIndex < gapRanges.size && gapRanges[gapIndex].first < declaration.lines.first) {
            val gap = gapRanges[gapIndex++]
            result += atom("${file.path}#rest:${gap.first}", AtomKind.REST, "$name lines ${gap.first}-${gap.last}", gap)
        }
        result +=
            atom(
                "${file.path}#${declaration.qualifiedName}:${declaration.lines.first}",
                AtomKind.DECLARATION,
                declaration.qualifiedName,
                declaration.lines,
            )
    }
    while (gapIndex < gapRanges.size) {
        val gap = gapRanges[gapIndex++]
        result += atom("${file.path}#rest:${gap.first}", AtomKind.REST, "$name lines ${gap.first}-${gap.last}", gap)
    }
    return result
}

/** A line with no behaviour of its own: blank, punctuation only, an import or package line, or a comment. */
internal fun trivialLine(line: String): Boolean = isTrivialSourceLine(line)
