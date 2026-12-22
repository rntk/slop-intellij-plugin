package dev.insight.review.atoms

import dev.insight.core.Hashing
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource

/** What an atom covers: a diff hunk (or a part of a large one), a source declaration, or file lines outside declarations. */
enum class AtomKind(
    /** The request's name for the kind. */
    val wire: String,
) {
    /** A diff hunk; rows are rows of [dev.insight.diff.ReviewFile.patch]. */
    HUNK("diff hunk"),

    /** A source declaration such as a method, property or class without members; rows are file lines. */
    DECLARATION("declaration"),

    /** A whole file, or a line-count chunk of one, without supported declarations; rows are file lines. */
    FILE("file"),

    /** Significant file lines outside every declaration, such as fields or top-level statements; rows are file lines. */
    REST("other lines"),
}

/**
 * The smallest summarized piece of a review: one diff hunk or one declaration. [rows] are 1-based inclusive rows of its
 * evidence, patch rows for [AtomKind.HUNK] and file lines otherwise; [text] is exactly those rows, one per line. With a
 * [source] the text is read from there each time and not kept.
 */
class ReviewAtom internal constructor(
    /** Unique within one extraction, such as `src/A.kt#3` for a hunk or `src/A.kt#Foo.bar:12` for a declaration. */
    val id: String,
    val path: String,
    val kind: AtomKind,
    /** A short reader label: a qualified name, or a hunk's enclosing section. */
    val label: String,
    val rows: IntRange,
    text: String,
    /** The `@@ … @@` header of a hunk; empty otherwise. */
    val header: String = "",
    /** Size used to find tiny atoms: changed rows for a hunk, non-blank lines otherwise. */
    val weight: Int = rows.count(),
    /** Content that needs no summary of its own, such as imports; merged with a neighbour without asking. */
    val trivial: Boolean = false,
    private val source: AtomTextSource? = null,
) {
    private val held: String? = text.takeIf { source == null }

    val text: String get() = held ?: checkNotNull(source).text(rows)

    /** Length of [text], without reading it. */
    val textLength: Int = text.length

    /** Hashes the content but not the position, so the same code moved by edits above it keeps its key. */
    val key: String =
        Hashing.sha256("atom", kind.name, path, label, positionFree(header), if (header.isEmpty()) text else text.removePrefix(header))

    /** The evidence lines with their row numbers, in order. */
    val lines: List<Pair<Int, String>> get() = text.split('\n').mapIndexed { index, line -> rows.first + index to line }

    private fun positionFree(header: String) = header.substringAfter("@@", "").substringAfter("@@", "").trim()

    /** Compares the text through [key], which hashes it, so no source is read. */
    override fun equals(other: Any?): Boolean =
        this === other ||
            other is ReviewAtom &&
            id == other.id &&
            path == other.path &&
            kind == other.kind &&
            label == other.label &&
            rows == other.rows &&
            header == other.header &&
            weight == other.weight &&
            trivial == other.trivial &&
            key == other.key

    override fun hashCode(): Int = 31 * id.hashCode() + key.hashCode()

    override fun toString(): String = "ReviewAtom($id, $kind, $rows)"
}

/**
 * Atoms of one file summarized together, in row order; a single atom when nothing was merged. [id] is the first atom's id,
 * so it is unique within one extraction. Citations may name any row of [atoms], never a gap between them.
 */
data class AtomUnit(
    val id: String,
    val path: String,
    val atoms: List<ReviewAtom>,
) {
    init {
        require(atoms.isNotEmpty() && atoms.all { it.path == path })
    }

    /** From the first atom's first row to the last atom's last row; may span gaps between declarations. */
    val rows: IntRange get() = atoms.first().rows.first..atoms.last().rows.last

    val kind: AtomKind get() = atoms.first().kind

    val label: String get() = atoms.map { it.label }.distinct().joinToString(" + ")

    val lineCount: Int get() = atoms.sumOf { it.rows.count() }

    val chars: Int get() = atoms.sumOf { it.textLength }

    /** Content key: the same atoms in the same file, wherever they now are. */
    val key: String by lazy(LazyThreadSafetyMode.PUBLICATION) { Hashing.sha256("unit", path, *atoms.map { it.key }.toTypedArray()) }

    /** Whether [row] is an evidence row of one of the atoms. */
    fun covers(row: Int): Boolean = atoms.any { row in it.rows }

    /** [first]..[last] split at gaps between atoms, keeping only evidence rows; empty when nothing remains. */
    fun clip(
        first: Int,
        last: Int,
    ): List<SummarySource.Rows> =
        atoms.mapNotNull { atom ->
            val from = maxOf(first, atom.rows.first)
            val to = minOf(last, atom.rows.last)
            if (from <= to) SummarySource.Rows(from, to) else null
        }

    /** The text of evidence rows [first]..[last], gap rows left out. */
    fun text(
        first: Int,
        last: Int,
    ): String =
        atoms
            .filter { it.rows.first <= last && it.rows.last >= first }
            .flatMap { it.lines }
            .filter { it.first in first..last }
            .joinToString("\n") { it.second }

    companion object {
        fun of(atoms: List<ReviewAtom>): AtomUnit = AtomUnit(atoms.first().id, atoms.first().path, atoms)
    }
}

/**
 * Immutable summaries of one file's [units] by unit id. Each [Summary] segment is a sentence whose [SummarySource.Rows]
 * name rows of its unit's evidence (patch rows for hunks, file lines otherwise).
 */
class FileAtoms(
    val units: List<AtomUnit>,
    summaries: Map<String, Summary> = emptyMap(),
) {
    private val ids = units.associateBy { it.id }
    val summaries: Map<String, Summary> = summaries.filterKeys { it in ids }

    fun summary(id: String): Summary? = summaries[id]

    fun unit(id: String): AtomUnit? = ids[id]

    /** Units still without a summary, in order. */
    fun missing(): List<AtomUnit> = units.filter { it.id !in summaries }

    val count: Int get() = summaries.size
    val total: Int get() = units.size
    val complete: Boolean get() = summaries.size == units.size

    /** These summaries with [added] replacing any for the same ids; ids of other units are ignored. */
    fun with(added: Map<String, Summary>): FileAtoms = FileAtoms(units, summaries + added.filterKeys { it in ids })

    /**
     * Summaries for [newUnits] whose content key matches a summarized unit here. Row citations move with the content,
     * so a hunk shifted by edits above it still cites the same lines.
     */
    fun retainedIn(newUnits: List<AtomUnit>): FileAtoms {
        val old = units.filter { it.id in summaries }.associateBy { it.key }
        val kept =
            newUnits.mapNotNull { unit ->
                if (ids[unit.id] == unit) return@mapNotNull summaries[unit.id]?.let { unit.id to it }
                val previous = old[unit.key] ?: return@mapNotNull null
                unit.id to summaries.getValue(previous.id).shifted(previous, unit)
            }
        return FileAtoms(newUnits, kept.toMap())
    }

    /** Copies [summary] from [from] to [to], whose atoms have the same content at possibly different rows. */
    private fun Summary.shifted(
        from: AtomUnit,
        to: AtomUnit,
    ): Summary =
        Summary(
            segments.map { segment ->
                SummarySegment(
                    segment.text,
                    segment.sources.map { source ->
                        if (source !is SummarySource.Rows) return@map source
                        val index = from.atoms.indexOfFirst { source.first in it.rows }
                        val delta = if (index < 0) 0 else to.atoms[index].rows.first - from.atoms[index].rows.first
                        SummarySource.Rows(source.first + delta, source.last + delta)
                    },
                )
            },
        )

    companion object {
        val EMPTY = FileAtoms(emptyList())
    }
}

/**
 * Immutable per-file [FileAtoms] indexed by path. Files without units are omitted from [files], so every entry in [files]
 * holds at least one unit.
 */
class AtomSummaries(
    files: Map<String, FileAtoms> = emptyMap(),
) {
    constructor(
        units: List<AtomUnit>,
        summaries: Map<String, Summary> = emptyMap(),
    ) : this(units.groupBy { it.path }.mapValues { (_, fileUnits) -> FileAtoms(fileUnits, summaries) })

    val files: Map<String, FileAtoms> = files.filterValues { it.units.isNotEmpty() }
    val units: List<AtomUnit> = this.files.values.flatMap { it.units }
    private val fileByUnitId: Map<String, FileAtoms> =
        buildMap {
            for (file in this@AtomSummaries.files.values) {
                for (unit in file.units) put(unit.id, file)
            }
        }

    fun file(path: String): FileAtoms = files[path] ?: FileAtoms.EMPTY

    fun summary(id: String): Summary? = fileByUnitId[id]?.summary(id)

    fun unit(id: String): AtomUnit? = fileByUnitId[id]?.unit(id)

    internal fun forPaths(paths: Set<String>): AtomSummaries =
        if (files.keys.all { it in paths }) this else AtomSummaries(files.filterKeys { it in paths })

    internal fun summaryCountsByFile(): Map<String, Int> = files.mapValues { it.value.count }

    internal fun byFile(paths: Set<String>): Map<String, FileAtoms> = paths.associateWith { file(it) }

    /** Units still without a summary, in order. */
    fun missing(): List<AtomUnit> = files.values.flatMap { it.missing() }

    val count: Int = this.files.values.sumOf { it.count }
    val total: Int = units.size
    val complete: Boolean get() = count == total

    /** These summaries with [added] replacing any for the same ids; ids of other units are ignored. */
    fun with(added: Map<String, Summary>): AtomSummaries {
        val addedByPath = HashMap<String, MutableMap<String, Summary>>()
        for ((id, summary) in added) {
            val unit = unit(id) ?: continue
            addedByPath.getOrPut(unit.path) { HashMap() }[id] = summary
        }
        if (addedByPath.isEmpty()) return this
        return AtomSummaries(files.mapValues { (path, file) -> addedByPath[path]?.let(file::with) ?: file })
    }

    /**
     * Summaries for [newUnits] whose content key matches a summarized unit here. Row citations move with the content,
     * so a hunk shifted by edits above it still cites the same lines.
     */
    fun retainedIn(newUnits: List<AtomUnit>): AtomSummaries =
        AtomSummaries(
            newUnits.groupBy { it.path }.mapValues { (path, fileUnits) ->
                files[path]?.retainedIn(fileUnits) ?: FileAtoms(fileUnits)
            },
        )

    /** Replaces the files of [paths] with their entries from [incoming], keeping every other file unchanged. */
    fun merge(
        incoming: AtomSummaries,
        paths: Set<String>,
    ): AtomSummaries {
        val merged = LinkedHashMap<String, FileAtoms>()
        for ((path, file) in files) {
            if (path !in paths) merged[path] = file
        }
        for ((path, file) in incoming.files) {
            if (path in paths) merged[path] = file
        }
        return AtomSummaries(merged)
    }
}

/** The rows one summary sentence describes, with their text, for showing only that snippet. */
data class AtomEvidence(
    val path: String,
    /** Evidence row ranges, 1-based inclusive: patch rows for hunks, file lines otherwise. */
    val rows: List<IntRange>,
    val kind: AtomKind,
    /** The cited rows' text, gaps between ranges left out. */
    val text: String,
)

/** One unit as a reader sees it: its atoms and its summary, if written. */
data class AtomEntry(
    val unit: AtomUnit,
    val summary: Summary?,
)

/** The units of one file in row order. */
data class AtomFile(
    val path: String,
    val entries: List<AtomEntry>,
)

/** What the UI shows: per file, ordered units with their summaries, and the evidence behind every sentence. */
class AtomDocument(
    val summaries: AtomSummaries,
) {
    val files: List<AtomFile> =
        summaries.files.map { (path, file) ->
            AtomFile(path, file.units.sortedBy { it.rows.first }.map { AtomEntry(it, file.summary(it.id)) })
        }

    private val byPath = files.associateBy { it.path }

    /** Every unit of [path], in row order; empty for a file without atoms. */
    fun file(path: String): AtomFile? = byPath[path]

    /** The unit of [path] whose evidence holds [row]. */
    fun unitAt(
        path: String,
        row: Int,
    ): AtomUnit? = byPath[path]?.entries?.firstOrNull { it.unit.covers(row) }?.unit

    /** The rows sentence [segment] of unit [unitId]'s summary cites; null without a summary, segment, or citation. */
    fun evidence(
        unitId: String,
        segment: Int,
    ): AtomEvidence? {
        val unit = summaries.unit(unitId) ?: return null
        val rows = summaries.summary(unitId)?.citedRows(segment).orEmpty()
        if (rows.isEmpty()) return null
        val text = rows.joinToString("\n") { unit.text(it.first, it.last) }
        return AtomEvidence(unit.path, rows, unit.kind, text)
    }
}
