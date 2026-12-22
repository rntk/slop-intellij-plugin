package dev.insight.review

import dev.insight.InsightBundle
import dev.insight.review.atoms.AtomSummaries
import java.util.IdentityHashMap

/** Which outline the Atoms view groups its files by. */
enum class AtomGrouping {
    TOPICS,
    GROUPING,

    /** Topics per atom unit (hunk, declaration, or merged group); rail cards stand beside units rather than whole files. */
    ATOM_TOPICS,
    ;

    val label: String get() =
        when (this) {
            TOPICS -> InsightBundle.message("atoms.grouping.topics")
            GROUPING -> InsightBundle.message("atoms.grouping.grouping")
            ATOM_TOPICS -> InsightBundle.message("atoms.grouping.atomTopics")
        }

    val noun: String get() =
        when (this) {
            TOPICS -> InsightBundle.message("atoms.noun.topic")
            GROUPING -> InsightBundle.message("atoms.noun.group")
            ATOM_TOPICS -> InsightBundle.message("atoms.noun.atomTopic")
        }
}

/**
 * Single-entry memo for a two-input projection: consecutive calls with unchanged inputs return the same result
 * reference until either input changes or [clear] is called.
 */
internal class IdentityMemo<A : Any, B : Any, R : Any>(
    private val firstByIdentity: Boolean = true,
) {
    private var lastA: A? = null
    private var lastB: B? = null
    private var lastResult: R? = null

    fun get(
        a: A,
        b: B,
        compute: (A, B) -> R,
    ): R {
        val sameA = if (firstByIdentity) lastA === a else lastA == a
        if (sameA && lastB === b) lastResult?.let { return it }
        return compute(a, b).also {
            lastA = a
            lastB = b
            lastResult = it
        }
    }

    fun clear() {
        lastA = null
        lastB = null
        lastResult = null
    }
}

/**
 * The Atoms view's working [summaries] and the [fingerprints] of the files they were written for.
 */
class ReviewAtoms {
    var summaries: AtomSummaries? = null
        private set

    /** Path to [ReviewSource.fingerprint] of the files [summaries] were extracted from. */
    var fingerprints: Map<String, String> = emptyMap()
        private set

    private val shown = IdentityHashMap<List<ReviewSource>, AtomSummaries>()

    fun save(
        summaries: AtomSummaries,
        fingerprints: Map<String, String>,
    ) {
        this.summaries = summaries
        this.fingerprints = fingerprints
        shown.clear()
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
        val incoming = summaries.forPaths(fingerprints.keys)
        val old = this.summaries
        if (old == null || this.fingerprints.keys.all { it in fingerprints }) {
            return save(incoming, this.fingerprints + fingerprints)
        }
        save(old.merge(incoming, fingerprints.keys), this.fingerprints + fingerprints)
    }

    /** Drops files that left the snapshot, whose atoms hold copies of their text; the disk cache restores them if they return. */
    fun retainPaths(paths: Set<String>) {
        val current = summaries ?: return
        if (fingerprints.keys.all { it in paths }) return
        val kept = fingerprints.filterKeys { it in paths }
        summaries = if (kept.isEmpty()) null else current.forPaths(kept.keys)
        fingerprints = kept
        shown.clear()
    }

    /** Forgets the per-file-list memos so they don't pin earlier snapshots' file lists. Call when the snapshot changes. */
    fun dropShown() {
        shown.clear()
    }

    /** The summaries of files unchanged in [files]; null before the first run. Changed files show as not summarized. */
    fun shownFor(files: List<ReviewSource>): AtomSummaries? {
        val summaries = summaries ?: return null
        shown[files]?.let { return it }
        if (shown.size >= MAX_SHOWN_CACHE) shown.clear()
        return atomsForUnchanged(summaries, fingerprints, files).also { shown[files] = it }
    }

    /** Whether every file in [files] has the same fingerprint as when [summaries] was written. */
    fun covers(files: List<ReviewSource>): Boolean = summaries != null && files.all { fingerprints[it.path] == it.fingerprint }

    /** Whether every file in [files] is covered by [summaries] and all of its units have summaries. */
    fun isCompleteFor(files: List<ReviewSource>): Boolean = covers(files) && shownFor(files)?.complete == true
}

/** View state of the Atoms page: the active outline [grouping] and the optional [scope] filter. */
class AtomViewState<S : ReviewSource> {
    var grouping = AtomGrouping.TOPICS

    /** The part of the review the view shows and runs on; null for the whole review. */
    var scope: AtomScope? = null

    private val scoped = IdentityMemo<AtomScope, List<S>, List<S>>(firstByIdentity = false)

    /** The files of [files] in [scope], the same list while neither changes so the view can tell when to rebuild. */
    fun filesIn(files: List<S>): List<S> {
        val scope = scope ?: return files
        return scoped.get(scope, files) { current, list -> list.filter { current.contains(it.path) } }
    }

    /** Forgets the memoized scoped list so it doesn't pin the previous snapshot's files. Call when the snapshot changes. */
    fun dropMemo() {
        scoped.clear()
    }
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
    fun contains(path: String): Boolean = path in paths || directory?.let { it.isEmpty() || path.startsWith("${it.trimEnd('/')}/") } == true
}

private const val MAX_SHOWN_CACHE = 4

/** [summaries] limited to the units of files whose fingerprint in [files] still matches [captured]. */
internal fun atomsForUnchanged(
    summaries: AtomSummaries,
    captured: Map<String, String>,
    files: List<ReviewSource>,
): AtomSummaries {
    val current = files.associate { it.path to it.fingerprint }
    val unchanged = summaries.files.keys.filterTo(HashSet()) { current[it] != null && current[it] == captured[it] }
    return summaries.forPaths(unchanged)
}
