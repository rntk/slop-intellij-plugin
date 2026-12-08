package dev.insight.review

import dev.insight.review.atoms.AtomSummaries

/** Which outline the Atoms view groups its files by. */
enum class AtomGrouping(
    val label: String,
) {
    TOPICS("Topics"),
    GROUPING("Grouping"),
}

/**
 * The Atoms view's summaries, kept in memory for the tab's life: the last run's [summaries], the [fingerprints] of the
 * files they were written for, and the grouping the view reads them in.
 */
class ReviewAtoms {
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
        val old = this.summaries ?: return save(summaries, fingerprints)
        val others = old.units.filter { it.path !in fingerprints }
        if (others.isEmpty()) return save(summaries, fingerprints)
        val units = others + summaries.units
        val written =
            buildMap {
                for (unit in others) old.summary(unit.id)?.let { put(unit.id, it) }
                for (unit in summaries.units) summaries.summary(unit.id)?.let { put(unit.id, it) }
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
    return AtomSummaries(units, units.mapNotNull { unit -> summaries.summary(unit.id)?.let { unit.id to it } }.toMap())
}
