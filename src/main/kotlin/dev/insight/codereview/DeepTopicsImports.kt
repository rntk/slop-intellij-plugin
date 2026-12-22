package dev.insight.codereview

import dev.insight.core.WHITESPACE_RUN
import dev.insight.review.RadarSymbolKind
import dev.insight.review.RadarSymbols
import dev.insight.review.normalizeTopic
import dev.insight.review.reviewFingerprint

/*
 * Import sections get their topics without a model. Each import line is its own atom labeled by the path it imports;
 * neighbouring imports with similar paths share their common prefix, so a library's imports read as one rail card while
 * unrelated imports keep their full names. Reasons name the topics of the project code imported, recomputed from the
 * current labels rather than saved, so they follow that code as it is classified again.
 */

/** A project declaration an import resolves to: its file and its name as the outline qualifies it, such as `Outer.Inner`. */
internal data class DeepTopicImportTarget(
    val absolutePath: String,
    val qualifiedName: String,
)

/**
 * One imported name: [path] as written without keywords or aliases, such as `com.example.Storage`; [lines] are its own
 * lines and [statement] those of the whole import statement or group it belongs to, such as Go's `import ( … )`;
 * [target] is set when it resolves to project code.
 */
internal data class DeepTopicImport(
    val path: String,
    val lines: IntRange,
    val target: DeepTopicImportTarget? = null,
    val statement: IntRange = lines,
)

/** A topic composed without a model, and the reason shown beside it. */
internal data class DeepTopicDerivation(
    val label: String,
    val reason: String,
)

internal const val DEEP_TOPIC_IMPORTS = "Imports"
private const val DEEP_TOPIC_IMPORTS_FALLBACK = "$DEEP_TOPIC_IMPORTS > Other"

/**
 * The share of their package segments that neighbouring imports must have in common to be grouped under that prefix:
 * `a.b.c.D` and `a.b.c.E` share all of `a.b.c`, `a.b.c.D` and `a.b.x.E` three of four, `a.b.C` and `a.x.D` only half.
 */
internal const val IMPORT_PREFIX_SIMILARITY = 0.75

private val IMPORT_KEYWORDS = setOf("import", "static", "use", "using", "pub", "type", "typeof", "require", "include", "#include", "export")
private val IMPORT_SEGMENT = Regex("""[^./:\\]+""")

/** The imported path of an import statement's [text], such as `a.b.C` for `import a.b.C as D;` or `fmt` for `f "fmt"`. */
internal fun deepTopicImportPath(text: String): String {
    val flat =
        text
            .replace(WHITESPACE_RUN, " ")
            .trim()
            .removeSuffix(";")
            .trim()
    Regex("""["'<]([^"'>]+)["'>]""").find(flat)?.let { return it.groupValues[1].trim() }
    Regex("""^from (\S+) import \(?\s*([\w.]+)""").find(flat)?.let { match ->
        val (module, name) = match.destructured
        return if (module.trimEnd('.').isEmpty()) name else "${module.trimEnd('.')}.$name"
    }
    var words = flat.split(' ')
    while (words.size > 1 && words.first().lowercase() in IMPORT_KEYWORDS) words = words.drop(1)
    val path =
        words
            .first()
            .substringBefore('{')
            .substringBefore(',')
            .removeSuffix("*")
            .trimEnd('.', ':', ';')
    return path.ifEmpty { flat }
}

/**
 * Splits [imports] outside the declarations [occupied] into atoms of kind [RadarSymbolKind.IMPORT], one per import line;
 * imports sharing a line, such as `from a import b, c`, share an atom.
 */
internal fun deepTopicImportUnits(
    file: CodeFile,
    imports: List<DeepTopicImport>,
    occupied: List<IntRange>,
    fileText: String = file.text,
): List<DeepTopicSource> {
    val free = imports.filter { import -> occupied.none { it.first <= import.lines.last && it.last >= import.lines.first } }
    if (free.isEmpty()) return emptyList()
    val lines = fileText.split('\n')
    val atoms = mutableListOf<MutableList<DeepTopicImport>>()
    for (import in free.sortedWith(compareBy({ it.lines.first }, { it.lines.last }))) {
        val last = atoms.lastOrNull()
        if (last != null && import.lines.first <= last.maxOf { it.lines.last }) last += import else atoms += mutableListOf(import)
    }
    var previousLines: IntRange? = null
    var previousImports: List<DeepTopicImport> = emptyList()
    return atoms.map { atom ->
        val first = atom.minOf { it.lines.first }.coerceIn(1, lines.size.coerceAtLeast(1))
        val last = atom.maxOf { it.lines.last }.coerceIn(first, lines.size.coerceAtLeast(first))
        val range = first..last
        val atomImports = atom.toList()
        val neighbourLine =
            if (previousLines != null && neighbours(previousLines, previousImports, range, atomImports, lines)) {
                previousLines.last
            } else {
                0
            }
        previousLines = range
        previousImports = atomImports
        val snippet = lines.subList(first - 1, last.coerceAtMost(lines.size)).joinToString("\n")
        DeepTopicSource(
            path = "${file.path}#$DEEP_TOPIC_IMPORT_NAME:$first",
            filePath = file.path,
            absolutePath = file.absolutePath,
            qualifiedName = atom.map { it.path }.distinct().joinToString(", "),
            symbolKind = RadarSymbolKind.IMPORT,
            lines = range,
            fileText = null,
            text = null,
            symbolCounts = RadarSymbols(mapOf(RadarSymbolKind.IMPORT to atom.size)),
            fingerprint = reviewFingerprint(file.path, DEEP_TOPIC_IMPORT_NAME, RadarSymbolKind.IMPORT.name, snippet),
            sourceFile = file,
            imports = atomImports,
            importNeighbourLine = neighbourLine,
        )
    }
}

private const val DEEP_TOPIC_IMPORT_NAME = "imports"
private val COMMENT_PREFIXES = listOf("//", "/*", "*", "#", "--")

/**
 * The topic of [target]: the most common topic among the [entries] of its file, `(qualified name, topic)`, that belong to
 * the declaration or its members; the file's most common topic when none does.
 */
internal fun deepTopicOfTarget(
    target: DeepTopicImportTarget,
    entries: List<Pair<String, String>>,
): String? {
    val name = target.qualifiedName
    val own = entries.filter { (qualified, _) -> name.isNotEmpty() && (qualified == name || qualified.startsWith("$name.")) }
    return mostCommon(own.map { it.second }) ?: mostCommon(entries.map { it.second })
}

/**
 * Groups import atoms that are neighbours in their file, with only blank lines, comments, or the lines of their import
 * statements between them, while every path in the group keeps [IMPORT_PREFIX_SIMILARITY] of its package in common.
 */
internal fun deepTopicImportGroups(importUnits: List<DeepTopicSource>): List<List<DeepTopicSource>> {
    val groups = mutableListOf<List<DeepTopicSource>>()
    for (atoms in importUnits.groupBy { it.absolutePath }.values) {
        val sorted = atoms.sortedBy { it.lines.first }
        var group = mutableListOf<DeepTopicSource>()
        for (atom in sorted) {
            val previous = group.lastOrNull()
            if (previous != null &&
                (atom.importNeighbourLine != previous.lines.last || !similarImports((group + atom).flatMap { it.imports }))
            ) {
                groups += group
                group = mutableListOf()
            }
            group += atom
        }
        if (group.isNotEmpty()) groups += group
    }
    return groups
}

private fun neighbours(
    aboveLines: IntRange,
    aboveImports: List<DeepTopicImport>,
    belowLines: IntRange,
    belowImports: List<DeepTopicImport>,
    lines: List<String>,
): Boolean {
    val statements = (aboveImports + belowImports).map { it.statement }
    return (aboveLines.last + 1 until belowLines.first).all { line ->
        val trimmed = lines.getOrNull(line - 1)?.trim().orEmpty()
        trimmed.isEmpty() || COMMENT_PREFIXES.any(trimmed::startsWith) || statements.any { line in it }
    }
}

/** Whether [imports] share at least [IMPORT_PREFIX_SIMILARITY] of the longest package among them, the last segment aside. */
private fun similarImports(imports: List<DeepTopicImport>): Boolean {
    val segments = imports.map { segmentsOf(it.path) }
    val common = commonSegments(segments)
    val longest = segments.maxOf { (it.size - 1).coerceAtLeast(1) }
    return common > 0 && common >= IMPORT_PREFIX_SIMILARITY * longest
}

private fun segmentsOf(path: String): List<MatchResult> = IMPORT_SEGMENT.findAll(path).toList()

private fun commonSegments(segments: List<List<MatchResult>>): Int {
    val shortest = segments.minOf { it.size }
    return (0 until shortest).firstOrNull { index -> segments.any { it[index].value != segments.first()[index].value } } ?: shortest
}

/** The name of a group of [paths]: the path itself, or their common prefix ending in `*`, such as `com.google.gson.*`. */
internal fun deepTopicImportName(paths: List<String>): String {
    val distinct = paths.distinct()
    if (distinct.size == 1) return distinct.single()
    val first = distinct.first()
    val segments = distinct.map(::segmentsOf)
    val common = commonSegments(segments)
    if (common == 0) return "$first and ${distinct.size - 1} more"
    val end = segments.first()[common - 1].range.last + 1
    val separator = first.drop(end).takeWhile { it in "./:\\" }.ifEmpty { "." }
    return first.take(end) + separator + "*"
}

/**
 * Composes the topics of the import atoms in one [group]: `Imports > ` and the name of its paths. Reasons list each
 * atom's imports with the topic [topicOf] gives the project code they resolve to.
 */
internal fun deriveImportGroupTopics(
    group: List<DeepTopicSource>,
    topicOf: (DeepTopicImportTarget) -> String?,
): Map<String, DeepTopicDerivation> {
    val paths = group.flatMap { atom -> atom.imports.map { it.path } }
    val name = deepTopicImportName(paths)
    val label = normalizeTopic("$DEEP_TOPIC_IMPORTS > ${topicPart(name)}") ?: DEEP_TOPIC_IMPORTS_FALLBACK
    val count = paths.distinct().size
    val header =
        if (count > 1) {
            "One of $count neighbouring imports grouped under $name without a model."
        } else {
            "Labeled by its path without a model."
        }
    return group.associate { atom ->
        atom.path to
            DeepTopicDerivation(
                label,
                buildString {
                    append(header)
                    for (import in atom.imports) {
                        append("\n• ${import.path}")
                        import.target
                            ?.let(topicOf)
                            ?.let(::normalizeTopic)
                            ?.let { append(" → $it") }
                    }
                },
            )
    }
}

/**
 * Derived topics of [importUnits] by unit path. An imported file shown in [units] uses their current [labels]; other
 * project files use their [saved] entries, `(qualified name, topic)` by absolute path.
 */
internal fun deriveImportTopics(
    importUnits: List<DeepTopicSource>,
    units: List<DeepTopicSource>,
    labels: Map<String, String>,
    saved: Map<String, List<Pair<String, String>>>,
): Map<String, DeepTopicDerivation> {
    if (importUnits.isEmpty()) return emptyMap()
    return deriveGroupedImportTopics(deepTopicImportGroups(importUnits), units, labels, saved)
}

/**
 * Derived topics of pre-grouped [importGroups] by unit path. An imported file shown in [units] uses their current
 * [labels]; other project files use their [saved] entries, `(qualified name, topic)` by absolute path.
 */
internal fun deriveGroupedImportTopics(
    importGroups: List<List<DeepTopicSource>>,
    units: List<DeepTopicSource>,
    labels: Map<String, String>,
    saved: Map<String, List<Pair<String, String>>>,
): Map<String, DeepTopicDerivation> {
    if (importGroups.isEmpty()) return emptyMap()
    val shown = units.groupBy { it.absolutePath }
    val entries = HashMap<String, List<Pair<String, String>>>()

    fun entriesOf(absolutePath: String) =
        entries.getOrPut(absolutePath) {
            shown[absolutePath]?.mapNotNull { unit -> labels[unit.path]?.let { unit.qualifiedName to it } } ?: saved[absolutePath].orEmpty()
        }
    val topicOf = { target: DeepTopicImportTarget -> deepTopicOfTarget(target, entriesOf(target.absolutePath)) }
    return importGroups.fold(HashMap()) { all, group -> all.apply { putAll(deriveImportGroupTopics(group, topicOf)) } }
}

/**
 * A topic level made of [value]: colons and `>` would read as level separators, and levels hold at most 60 characters,
 * of which a long path keeps its end.
 */
private fun topicPart(value: String): String {
    val clean =
        value
            .replace("::", ".")
            .replace(':', '.')
            .replace('>', ' ')
            .trim()
    return if (clean.length <= 60) clean else "…" + clean.takeLast(59).trim()
}

/** The most frequent of [values], the first seen among equals; null when empty. */
private fun <T> mostCommon(values: List<T>): T? {
    if (values.isEmpty()) return null
    val counts = values.groupingBy { it }.eachCount()
    val best = counts.values.max()
    return values.first { counts.getValue(it) == best }
}
