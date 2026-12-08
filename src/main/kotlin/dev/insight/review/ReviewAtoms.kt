package dev.insight.review

import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomSummaryCache

/** Which outline the Atoms view groups its files by. */
enum class AtomGrouping(
    val label: String,
) {
    TOPICS("Topics"),
    GROUPING("Grouping"),
}

/**
 * The Atoms view's working summaries, the [fingerprints] of the files they were written for, and the view's grouping.
 */
class ReviewAtoms internal constructor(private val cache: AtomSummaryCache?) {
    constructor() : this(null)

    var summaries: AtomSummaries? = null
        private set

    /** Path to [ReviewSource.fingerprint] of the files [summaries] were extracted from. */
    var fingerprints: Map<String, String> = emptyMap()
        private set

    var grouping = AtomGrouping.TOPICS

    /** The part of the review the view shows and runs on; null for the whole review. */
    var scope: AtomScope? = null

    private var scoped: Triple<AtomScope?, List<ReviewSource>, List<ReviewSource>>? = null
    private var shown: Triple<AtomSummaries, List<ReviewSource>, AtomSummaries>? = null

    internal suspend fun restore(files: List<ReviewSource>, current: () -> Boolean): Boolean {
        val cache = cache ?: return false
        val before = fingerprints
        val pending = files.filter { before[it.path] != it.fingerprint }
        val restored = cache.restore(pending)
        if (restored.isEmpty() || !current()) return false
        val loaded = pending.filter { it.path in restored && fingerprints[it.path] == before[it.path] }
        if (loaded.isEmpty()) return false
        val stores = loaded.map { restored.getValue(it.path) }
        val units = stores.flatMap { it.units }
        val written = buildMap {
            for (store in stores) {
                for (unit in store.units) store.summary(unit.id)?.let { put(unit.id, it) }
            }
        }
        merge(AtomSummaries(units, written), loaded.associate { it.path to it.fingerprint })
        return true
    }

    internal suspend fun persist(
        files: List<ReviewSource>,
        summaries: Map<String, AtomSummaries>,
    ) {
        cache?.save(files, summaries)
    }

    /** The files of [files] in [scope], the same list while neither changes so the view can tell when to rebuild. */
    fun <T : ReviewSource> filesIn(files: List<T>): List<T> {
        val scope = scope ?: return files
        scoped?.let { (forScope, forFiles, result) ->
            // The cached result is a sublist of the identical input list, so it has the same element type.
            @Suppress("UNCHECKED_CAST")
            if (forScope == scope && forFiles === files) return result as List<T>
        }
        return files.filter { scope.contains(it.path) }.also { scoped = Triple(scope, files, it) }
    }

    fun save(
        summaries: AtomSummaries,
        fingerprints: Map<String, String>,
    ) {
        this.summaries = summaries
        this.fingerprints = fingerprints
        shown = null
    }

    /**
     * Saves a run over the files of [fingerprints], such as a scope's, keeping the summaries of every other file: units
     * and fingerprints are per file, so runs over different scopes add up.
     */
    fun merge(
        summaries: AtomSummaries,
        fingerprints: Map<String, String>,
    ) {
        if (fingerprints.isEmpty()) return
        val incoming =
            if (summaries.units.all { it.path in fingerprints }) summaries else summaries.subset(summaries.units.filter { it.path in fingerprints })
        val old = this.summaries ?: return save(incoming, fingerprints)
        val others = old.units.filter { it.path !in fingerprints }
        if (this.fingerprints.keys.all { it in fingerprints }) return save(incoming, fingerprints)
        val units = others + incoming.units
        val written =
            buildMap {
                for (unit in others) old.summary(unit.id)?.let { put(unit.id, it) }
                for (unit in incoming.units) incoming.summary(unit.id)?.let { put(unit.id, it) }
            }
        save(AtomSummaries(units, written), this.fingerprints + fingerprints)
    }

    /** The summaries of files unchanged in [files]; null before the first run. Changed files show as not summarized. */
    fun shownFor(files: List<ReviewSource>): AtomSummaries? {
        val summaries = summaries ?: return null
        shown?.let { (forSummaries, forFiles, result) -> if (forSummaries === summaries && forFiles === files) return result }
        return atomsForUnchanged(summaries, fingerprints, files).also { shown = Triple(summaries, files, it) }
    }

    /** Whether every file in [files] has the same fingerprint as when [summaries] was written. */
    fun covers(files: List<ReviewSource>): Boolean =
        summaries != null && files.all { fingerprints[it.path] == it.fingerprint }

    /** Whether [summaries] was written for the exact same file set and fingerprints as [files], so its merge plan can resume. */
    fun matchesSnapshot(files: List<ReviewSource>): Boolean =
        summaries != null && files.size == fingerprints.size && files.all { fingerprints[it.path] == it.fingerprint }

    /** Whether every file in [files] is covered by [summaries] and all of its units have summaries. */
    fun isCompleteFor(files: List<ReviewSource>): Boolean =
        covers(files) && shownFor(files)?.complete == true
}

/**
 * A part of a review for the Atoms view: the files at [paths] and, for a directory, every file under [directory], so files
 * that later join the directory stay in scope. [label] names it in the view.
 */
data class AtomScope(
    val label: String,
    val paths: Set<String>,
    val directory: String? = null,
) {
    fun contains(path: String): Boolean =
        path in paths || directory?.let { it.isEmpty() || path.startsWith("${it.trimEnd('/')}/") } == true
}

/** [summaries] limited to the units of files whose fingerprint in [files] still matches [captured]. */
internal fun atomsForUnchanged(
    summaries: AtomSummaries,
    captured: Map<String, String>,
    files: List<ReviewSource>,
): AtomSummaries {
    val current = files.associate { it.path to it.fingerprint }
    if (summaries.units.all { current[it.path] != null && current[it.path] == captured[it.path] }) return summaries
    val units = summaries.units.filter { current[it.path] != null && current[it.path] == captured[it.path] }
    return summaries.subset(units)
}
