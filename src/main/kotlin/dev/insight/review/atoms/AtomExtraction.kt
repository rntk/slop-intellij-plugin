package dev.insight.review.atoms

import dev.insight.diff.ReviewFile
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.walkHunks

/** Limits of atom extraction. */
data class AtomExtractOptions(
    /** Atoms longer than this are split into consecutive parts, so one summary never covers a whole large file. */
    val maxAtomLines: Int = 200,
    /** Lines outside declarations become an atom only with at least this many significant lines. */
    val minRestLines: Int = 3,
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
)

/** One atom per hunk of every file, in file then patch order; large hunks are split into parts. Blank patches yield nothing. */
fun diffAtoms(
    files: List<ReviewFile>,
    options: AtomExtractOptions = AtomExtractOptions(),
): List<ReviewAtom> = files.flatMap { file -> walkHunks(file).flatMap { hunkAtoms(it, options) } }

private fun hunkAtoms(
    hunk: WalkHunk,
    options: AtomExtractOptions,
): List<ReviewAtom> {
    val lines =
        hunk.patch
            .replace("\r\n", "\n")
            .removeSuffix("\n")
            .split('\n')
    if (lines.all { it.isBlank() }) return emptyList()
    val label = hunk.section.ifEmpty { if (hunk.wholeFile) hunk.path.substringAfterLast('/') else "Hunk ${hunk.index}" }
    val changed = lines.filterIndexed { index, line -> !(index == 0 && !hunk.wholeFile) && isChanged(line) }
    val trivial = changed.isNotEmpty() && changed.all { trivialLine(it.drop(1)) }
    val parts = lines.chunked(options.maxAtomLines.coerceAtLeast(1))
    return parts.mapIndexed { part, slice ->
        val first = hunk.patchRow + part * options.maxAtomLines
        val sliceChanged = slice.filterIndexed { index, line -> !(part == 0 && index == 0 && !hunk.wholeFile) && isChanged(line) }
        ReviewAtom(
            id = if (parts.size == 1) hunk.id else "${hunk.id}.${part + 1}",
            path = hunk.path,
            kind = AtomKind.HUNK,
            label = if (parts.size == 1) label else "$label (part ${part + 1} of ${parts.size})",
            rows = first until first + slice.size,
            text = slice.joinToString("\n"),
            header = hunk.header,
            weight = sliceChanged.size,
            trivial = trivial,
        )
    }
}

/** Hunk bodies hold no file headers, so every leading `+` or `-` marks a changed row. */
private fun isChanged(line: String) = line.startsWith("+") || line.startsWith("-")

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
    val lines =
        file.text
            .replace("\r\n", "\n")
            .split('\n')
            .let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }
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
                trivial = lines.subList(rows.first - 1, rows.last).all { trivialLine(it) },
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
    val result = mutableListOf<ReviewAtom>()

    fun rest(range: IntRange) {
        if (range.isEmpty()) return
        val significant = range.count { !trivialLine(lines[it - 1]) }
        if (significant < options.minRestLines) return
        // Trim imports, braces and blank lines at the edges so the rows are what a reader would select.
        val first = range.first { !trivialLine(lines[it - 1]) }
        val last = range.last { !trivialLine(lines[it - 1]) }
        result += atom("${file.path}#rest:$first", AtomKind.REST, "$name lines $first-$last", first..last)
    }
    var next = 1
    for (declaration in kept) {
        rest(next until declaration.lines.first)
        result +=
            atom(
                "${file.path}#${declaration.qualifiedName}:${declaration.lines.first}",
                AtomKind.DECLARATION,
                declaration.qualifiedName,
                declaration.lines,
            )
        next = declaration.lines.last + 1
    }
    rest(next..lines.size)
    return result
}

private val TRIVIAL_PREFIXES = listOf("import ", "package ", "using ", "#include", "from ", "require(", "//", "/*", "*", "#!", "@file:")

/** A line with no behaviour of its own: blank, punctuation only, an import or package line, or a comment. */
internal fun trivialLine(line: String): Boolean {
    val text = line.trim()
    return text.isEmpty() || text.all { it in "{}()[];,." } || TRIVIAL_PREFIXES.any { text.startsWith(it) }
}
