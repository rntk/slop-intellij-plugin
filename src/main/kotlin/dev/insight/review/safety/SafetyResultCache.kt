package dev.insight.review.safety

import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource
import dev.insight.model.reviewFingerprint
import dev.insight.review.LineSide
import dev.insight.review.ReviewCacheSession
import dev.insight.review.ReviewDiskCache
import dev.insight.review.reviewJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One file's saved scan. [focus] is the focus text of the run it came from, empty for none. */
data class CachedSafetyFile(
    val findings: List<SafetyFinding>,
    val coverage: SafetyCoverage,
    val problems: List<SafetyProblem>,
    val focus: String,
)

/**
 * LLM scan results per file, keyed by the file's evidence and a string describing the run configuration, so an edited file
 * or a different configuration never shows old results. Rows and problems are kept with the findings, so a restored
 * partial scan still says what it did not check.
 */
internal class SafetyResultCache(
    private val disk: ReviewDiskCache,
) {
    /** The saved results of [files] by path; files without a readable entry are absent. */
    suspend fun restore(
        files: List<ReviewSource>,
        configuration: String,
    ): Map<String, CachedSafetyFile> {
        if (files.isEmpty()) return emptyMap()
        disk.preload(SLOT)
        return withContext(Dispatchers.IO) {
            val entries =
                disk.read(SLOT) { results ->
                    val saved = results.getValue(ReviewDiskCache.SAFETY)
                    files.mapNotNull { file -> saved[key(file, configuration)]?.let { file to it } }
                }
            buildMap {
                for ((file, encoded) in entries) {
                    ensureActive()
                    decode(encoded, file.path)?.let { put(file.path, it) }
                }
            }
        }
    }

    /**
     * Saves what [run] found in each of [files]. A file without coverage, or of which nothing was sent, is not saved: an
     * empty entry would later read as a scan that found nothing. An incomplete result never replaces one that covers rows it
     * missed: its findings, coverage and problems are added to that one.
     */
    suspend fun save(
        files: List<ReviewSource>,
        configuration: String,
        focus: String,
        run: SafetyRun,
    ) {
        val coverage = run.coverage.groupBy { it.path }
        val findings = run.findings.groupBy { it.location.path }
        val problems = problemsByFile(run.problems)
        val updates =
            files.mapNotNull { file ->
                val covered = coverage[file.path]?.singleOrNull() ?: return@mapNotNull null
                if (!covered.complete && !covered.anySent) return@mapNotNull null
                key(file, configuration) to
                    CachedSafetyFile(findings[file.path].orEmpty(), covered, problems[file.path].orEmpty(), focus)
            }
        if (updates.isEmpty()) return
        disk.preload(SLOT)
        withContext(Dispatchers.IO) {
            disk.results(SLOT, save = true) { results ->
                val saved = results.getValue(ReviewDiskCache.SAFETY)
                for ((key, update) in updates) {
                    val previous = saved.remove(key)?.let { decode(it, update.coverage.path) }
                    saved[key] = encode(previous?.withRescan(update) ?: update)
                }
                val oldest = saved.keys.iterator()
                repeat((saved.size - maxOf(ReviewCacheSession.MAX_ENTRIES, files.size)).coerceAtLeast(0)) {
                    oldest.next()
                    oldest.remove()
                }
            }
        }
    }

    /** What to keep after a rescan of the same text that found [new]. */
    private fun CachedSafetyFile.withRescan(new: CachedSafetyFile): CachedSafetyFile {
        if (!keepsEarlier(coverage, new.coverage)) return new
        return copy(
            findings = mergeFindings(findings + new.findings),
            coverage = coverage.with(new.coverage),
            problems = problemsOfKept(coverage.path, problems, new.problems, new.coverage),
        )
    }

    // Bump when the scan prompts, finding rules or the stored representation change. A patch and a source have different rows.
    private fun key(
        file: ReviewSource,
        configuration: String,
    ) = reviewFingerprint("safety-scan-2", (file is PatchSource).toString(), file.path, file.fingerprint, configuration)

    private fun encode(file: CachedSafetyFile): String =
        reviewJson.toJson(
            SavedFile(
                path = file.coverage.path,
                focus = file.focus,
                totalRows = file.coverage.totalRows,
                sent = file.coverage.sent.map(::rows),
                partial = file.coverage.partial.map(::rows),
                missing = file.coverage.missing.map(::rows),
                problems = file.problems.map { SavedProblem(it.message, it.rows?.let(::rows), it.requestFiles.ifEmpty { null }) },
                findings =
                    file.findings.map {
                        SavedFinding(
                            it.source,
                            it.origin,
                            it.rule,
                            it.title,
                            it.detail,
                            it.severity,
                            it.location.lines?.let(::rows),
                            it.location.side,
                            it.excerpt,
                            it.score,
                            it.suggestion,
                            it.onChangedLine,
                            it.citedLinesSent,
                        )
                    },
            ),
        )

    /** Gson leaves absent fields null whatever their type, so every required one is checked; a damaged entry is dropped. */
    private fun decode(
        encoded: String,
        path: String,
    ): CachedSafetyFile? =
        runCatching {
            val saved = reviewJson.fromJson(encoded, SavedFile::class.java)
            require(saved.path == path)
            val total = requireNotNull(saved.totalRows)
            val coverage =
                SafetyCoverage(
                    path,
                    total,
                    requireNotNull(saved.sent).map(::range),
                    requireNotNull(saved.partial).map(::range),
                    requireNotNull(saved.missing).map(::range),
                )
            val problems =
                requireNotNull(saved.problems).map {
                    val requestFiles = it.requestFiles.orEmpty()
                    SafetyProblem(
                        requireNotNull(it.message),
                        path.takeIf { requestFiles.isEmpty() },
                        it.rows?.let(::range),
                        requestFiles,
                    )
                }
            val findings =
                requireNotNull(saved.findings).map {
                    SafetyFinding(
                        requireNotNull(it.source),
                        requireNotNull(it.origin),
                        requireNotNull(it.rule),
                        requireNotNull(it.title),
                        requireNotNull(it.detail),
                        requireNotNull(it.severity),
                        SafetyLocation(path, it.lines?.let(::range), requireNotNull(it.side)),
                        requireNotNull(it.excerpt),
                        it.score,
                        it.suggestion,
                        it.onChangedLine,
                        it.citedLinesSent,
                    )
                }
            CachedSafetyFile(findings, coverage, problems, requireNotNull(saved.focus))
        }.getOrNull()

    private fun rows(range: IntRange) = listOf(range.first, range.last)

    private fun range(rows: List<Int>): IntRange {
        require(rows.size == 2 && rows[0] >= 1 && rows[0] <= rows[1])
        return rows[0]..rows[1]
    }

    private class SavedFile(
        val path: String?,
        val focus: String?,
        val totalRows: Int?,
        val sent: List<List<Int>>?,
        val partial: List<List<Int>>?,
        val missing: List<List<Int>>?,
        val problems: List<SavedProblem>?,
        val findings: List<SavedFinding>?,
    )

    private class SavedProblem(
        val message: String?,
        val rows: List<Int>?,
        val requestFiles: List<String>?,
    )

    private class SavedFinding(
        val source: SafetySource?,
        val origin: String?,
        val rule: String?,
        val title: String?,
        val detail: String?,
        val severity: SafetySeverity?,
        val lines: List<Int>?,
        val side: LineSide?,
        val excerpt: String?,
        val score: Double?,
        val suggestion: String?,
        val onChangedLine: Boolean?,
        val citedLinesSent: Boolean?,
    )

    private companion object {
        const val SLOT = "safety"
    }
}
