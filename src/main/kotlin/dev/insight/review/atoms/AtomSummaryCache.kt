package dev.insight.review.atoms

import dev.insight.review.ReviewAtoms
import dev.insight.review.ReviewCacheSession
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewSource
import dev.insight.review.Summary
import dev.insight.review.SummarySource
import dev.insight.review.evidenceText
import dev.insight.review.reviewFingerprint
import dev.insight.review.reviewJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A project's per-file merge plans and cited summaries, shared across review scopes of the same mode. */
internal class AtomSummaryCache(
    private val disk: ReviewDiskCache,
    mode: String,
) {
    private val slot = "atoms:$mode"

    suspend fun restore(files: List<ReviewSource>): Map<String, FileAtoms> {
        if (files.isEmpty()) return emptyMap()
        disk.preload(slot)
        return withContext(Dispatchers.IO) {
            val entries =
                disk.read(slot) { results ->
                    val saved = results.getValue(ReviewDiskCache.ATOMS)
                    files.mapNotNull { file -> saved[key(file)]?.let { file to it } }
                }
            buildMap {
                for ((file, encoded) in entries) {
                    ensureActive()
                    decode(encoded, file)?.let { put(file.path, it) }
                }
            }
        }
    }

    /** Restores any cached entries of [files] not yet in [target] and merges them into [target] while [current] holds. */
    suspend fun restoreInto(
        target: ReviewAtoms,
        files: List<ReviewSource>,
        current: () -> Boolean,
    ): Boolean {
        val before = target.fingerprints
        val pending = files.filter { before[it.path] != it.fingerprint }
        val restored = restore(pending)
        if (restored.isEmpty() || !current()) return false
        val loaded = pending.filter { it.path in restored && target.fingerprints[it.path] == before[it.path] }
        if (loaded.isEmpty()) return false
        target.merge(
            AtomSummaries(loaded.associate { it.path to restored.getValue(it.path) }),
            loaded.associate { it.path to it.fingerprint },
        )
        return true
    }

    suspend fun save(
        files: List<ReviewSource>,
        summaries: Map<String, FileAtoms>,
    ) {
        if (summaries.isEmpty()) return
        disk.preload(slot)
        withContext(Dispatchers.IO) {
            val updates = files.mapNotNull { file -> summaries[file.path]?.let { key(file) to encode(it) } }
            disk.results(slot, save = true) { results ->
                val saved = results.getValue(ReviewDiskCache.ATOMS)
                for ((key, update) in updates) {
                    val latest = if (update.complete) update else combine(saved[key]?.let(::read), update)
                    saved.remove(key)
                    saved[key] = reviewJson.toJson(latest)
                }
                val oldest = saved.keys.iterator()
                repeat((saved.size - maxOf(ReviewCacheSession.MAX_ENTRIES, files.size)).coerceAtLeast(0)) {
                    oldest.next()
                    oldest.remove()
                }
            }
        }
    }

    // Bump when atom extraction, generation rules or the stored representation change.
    private fun key(file: ReviewSource) = reviewFingerprint("atoms-3", file.path, file.fingerprint)

    /** A concurrent partial save or interrupted regeneration cannot replace a complete plan. */
    private fun combine(
        previous: SavedFile?,
        update: SavedFile,
    ): SavedFile {
        if (previous == null) return update
        if (previous.complete) return previous
        if (previous.units.map { it.atoms } != update.units.map { it.atoms }) {
            return if (previous.count > update.count) previous else update
        }
        return SavedFile(update.units.zip(previous.units) { new, old -> new.copy(summary = new.summary ?: old.summary) })
    }

    private fun encode(summaries: FileAtoms): SavedFile =
        SavedFile(
            summaries.units.map { unit ->
                SavedUnit(
                    unit.atoms.map { atom ->
                        SavedAtom(atom.id, atom.kind, atom.label, atom.rows.first, atom.rows.last, atom.header, atom.weight, atom.trivial)
                    },
                    summaries.summary(unit.id)?.encode(),
                )
            },
        )

    private fun decode(
        encoded: String,
        file: ReviewSource,
    ): FileAtoms? =
        runCatching {
            val saved = read(encoded) ?: return null
            if (saved.units.isEmpty()) return FileAtoms.EMPTY
            val evidence = file.evidenceText ?: return null
            val lines = evidenceLines(evidence)
            val source = AtomTextSource.of(file, evidence)
            val ids = HashSet<String>()
            val summaries = HashMap<String, Summary>()
            val units =
                saved.units.map { entry ->
                    val atoms =
                        entry.atoms.map { atom ->
                            require(atom.first in 1..atom.last && atom.last <= lines.size && ids.add(atom.id))
                            require(atom.kind.dialect == file.dialect)
                            val text = lines.subList(atom.first - 1, atom.last).joinToString("\n")
                            ReviewAtom(
                                atom.id,
                                file.path,
                                atom.kind,
                                atom.label,
                                atom.first..atom.last,
                                text,
                                atom.header,
                                atom.weight,
                                atom.trivial,
                                source,
                            )
                        }
                    val unit = AtomUnit.of(atoms)
                    entry.summary
                        ?.let(Summary::decode)
                        ?.takeIf { summary ->
                            summary.segments.all { segment ->
                                segment.sources.all { rows ->
                                    rows is SummarySource.Rows && atoms.any { rows.first in it.rows && rows.last in it.rows }
                                }
                            }
                        }?.let { summaries[unit.id] = it }
                    unit
                }
            FileAtoms(units, summaries)
        }.getOrNull()

    private fun read(encoded: String): SavedFile? =
        runCatching { reviewJson.fromJson(encoded, SavedFile::class.java).takeIf { it.units.all { unit -> unit.atoms.isNotEmpty() } } }
            .getOrNull()

    private data class SavedFile(
        val units: List<SavedUnit>,
    ) {
        val count: Int get() = units.count { it.summary != null }
        val complete: Boolean get() = count == units.size
    }

    private data class SavedUnit(
        val atoms: List<SavedAtom>,
        val summary: String?,
    )

    // Text is recovered from the matching snapshot, so the cache need only store the structure and citations.
    private data class SavedAtom(
        val id: String,
        val kind: AtomKind,
        val label: String,
        val first: Int,
        val last: Int,
        val header: String,
        val weight: Int,
        val trivial: Boolean,
    )
}
