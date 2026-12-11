package dev.insight.diff

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

const val DEFAULT_MAX_TREND_COMMITS = 100

enum class CommitFileStatus {
    ADDED,
    MODIFIED,
    DELETED,
    RENAMED,
}

data class CommitFileChange(
    val path: String,
    val status: CommitFileStatus,
    val oldPath: String? = null,
)

data class CommitSummary(
    val hash: String,
    val shortHash: String,
    val subject: String,
    val author: String,
    val timestampSeconds: Long,
    val changes: List<CommitFileChange>,
)

data class CommitRangeHistory(
    val range: String,
    val repository: String,
    val baselineHash: String?,
    val baselineShortHash: String?,
    val baselineSubject: String?,
    val baselineTimestampSeconds: Long?,
    val commits: List<CommitSummary>,
    val truncated: Boolean = false,
)

internal data class MetricTrendPoint(
    val hash: String,
    val shortHash: String,
    val subject: String,
    val author: String,
    val timestampSeconds: Long,
    val isBaseline: Boolean,
    val totals: MetricVector,
    val changedFiles: List<String>,
) {
    fun value(metric: Metric): Int = totals[metric] ?: 0
}

internal data class MetricTrend(
    val range: String,
    val repository: String,
    val points: List<MetricTrendPoint>,
    val trackedFilesCount: Int,
    val skippedFilesCount: Int,
    val truncated: Boolean = false,
) {
    fun stepDelta(
        index: Int,
        metric: Metric,
    ): Int {
        if (index <= 0 || index >= points.size) return 0
        return points[index].value(metric) - points[index - 1].value(metric)
    }

    fun totalDelta(
        index: Int,
        metric: Metric,
    ): Int {
        if (index <= 0 || index >= points.size) return 0
        return points[index].value(metric) - points.first().value(metric)
    }

    fun overallDelta(metric: Metric): Int {
        if (points.size < 2) return 0
        return points.last().value(metric) - points.first().value(metric)
    }
}

internal sealed interface MetricTrendResult {
    data object Idle : MetricTrendResult

    data class Loading(
        val range: String,
        val done: Int = 0,
        val total: Int = 0,
    ) : MetricTrendResult

    data class Failed(
        val range: String,
        val message: String,
    ) : MetricTrendResult

    data class Ready(
        val trend: MetricTrend,
    ) : MetricTrendResult
}

internal fun validateCommitRange(range: String): String {
    val trimmed = range.trim()
    require(
        trimmed.isNotEmpty() &&
            trimmed.length <= 200 &&
            trimmed.none { it.isISOControl() || it.isWhitespace() } &&
            !trimmed.startsWith("-"),
    ) {
        "Commit range must be a valid Git revision or range like HEAD~10..main (1–200 characters, no spaces)."
    }
    return trimmed
}

internal fun defaultTrendRange(comparison: ReviewComparison): String {
    val req = comparison.request
    return when (req.mode) {
        ReviewDiffMode.REVISIONS, ReviewDiffMode.MERGE_BASE -> "${req.base}..${req.target}"
        ReviewDiffMode.LOCAL, ReviewDiffMode.WORKING_TREE -> "HEAD~10..HEAD"
    }
}

internal fun aggregateMetricVectors(vectors: Collection<MetricVector>): MetricVector {
    if (vectors.isEmpty()) return emptyMap()
    val result = linkedMapOf<Metric, Int>()
    for (vector in vectors) {
        for ((metric, value) in vector) {
            result[metric] = if (metric.summed) (result[metric] ?: 0) + value else maxOf(result[metric] ?: 0, value)
        }
    }
    return result
}

internal fun parseCommitLogOutput(output: String): List<CommitSummary> {
    if (output.isBlank()) return emptyList()
    val commits = mutableListOf<CommitSummary>()
    for (rawRecord in output.split('\u001e')) {
        val record = rawRecord.trim()
        if (record.isEmpty()) continue
        val lines = record.lines()
        val header = lines.first().split('\u001f', limit = 5)
        if (header.size < 5) continue
        val hash = header[0].trim()
        val shortHash = header[1].trim()
        val timestampSeconds = header[2].trim().toLongOrNull() ?: 0L
        val author = header[3]
        val subject = header[4]
        val changes = mutableListOf<CommitFileChange>()
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val parts = line.split('\t')
            val statusCode = parts.firstOrNull()?.trim().orEmpty()
            when {
                statusCode == "A" && parts.size >= 2 ->
                    changes += CommitFileChange(unquoteGitPath(parts[1]), CommitFileStatus.ADDED)
                (statusCode == "M" || statusCode == "T") && parts.size >= 2 ->
                    changes += CommitFileChange(unquoteGitPath(parts[1]), CommitFileStatus.MODIFIED)
                statusCode == "D" && parts.size >= 2 ->
                    changes += CommitFileChange(unquoteGitPath(parts[1]), CommitFileStatus.DELETED)
                statusCode.startsWith("R") && parts.size >= 3 ->
                    changes += CommitFileChange(unquoteGitPath(parts[2]), CommitFileStatus.RENAMED, unquoteGitPath(parts[1]))
                statusCode.startsWith("C") && parts.size >= 3 ->
                    changes += CommitFileChange(unquoteGitPath(parts[2]), CommitFileStatus.ADDED)
            }
        }
        commits += CommitSummary(hash, shortHash, subject, author, timestampSeconds, changes)
    }
    return commits
}

private fun unquoteGitPath(raw: String): String {
    if (raw.length < 2 || raw.first() != '"' || raw.last() != '"') return raw
    val bytes = ByteArrayOutputStream()
    var i = 1
    val end = raw.length - 1
    while (i < end) {
        val c = raw[i]
        if (c == '\\' && i + 1 < end) {
            val next = raw[i + 1]
            when {
                next in '0'..'7' && i + 3 < end && raw[i + 2] in '0'..'7' && raw[i + 3] in '0'..'7' -> {
                    val octal = raw.substring(i + 1, i + 4).toInt(8)
                    bytes.write(octal)
                    i += 4
                }
                next == 'n' -> {
                    bytes.write('\n'.code)
                    i += 2
                }
                next == 'r' -> {
                    bytes.write('\r'.code)
                    i += 2
                }
                next == 't' -> {
                    bytes.write('\t'.code)
                    i += 2
                }
                next == 'b' -> {
                    bytes.write('\b'.code)
                    i += 2
                }
                next == 'f' -> {
                    bytes.write('\u000c'.code)
                    i += 2
                }
                else -> {
                    bytes.write(next.toString().toByteArray(Charsets.UTF_8))
                    i += 2
                }
            }
        } else {
            bytes.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
    }
    return bytes.toString(Charsets.UTF_8)
}

internal suspend fun computeMetricTrend(
    history: CommitRangeHistory,
    readFile: suspend (revision: String, path: String) -> String?,
    countFile: suspend (path: String, text: String) -> MetricVector?,
    onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
): MetricTrend {
    if (history.commits.isEmpty()) {
        return MetricTrend(history.range, history.repository, emptyList(), 0, 0, history.truncated)
    }

    val seenInRange = HashSet<String>()
    val baselinePaths = LinkedHashSet<String>()
    for (commit in history.commits) {
        for (change in commit.changes) {
            when (change.status) {
                CommitFileStatus.ADDED -> seenInRange.add(change.path)
                CommitFileStatus.MODIFIED, CommitFileStatus.DELETED -> {
                    if (change.path !in seenInRange) baselinePaths.add(change.path)
                    seenInRange.add(change.path)
                }
                CommitFileStatus.RENAMED -> {
                    val oldPath = change.oldPath
                    if (oldPath != null) {
                        if (oldPath !in seenInRange) baselinePaths.add(oldPath)
                        seenInRange.add(oldPath)
                    }
                    seenInRange.add(change.path)
                }
            }
        }
    }

    val state = linkedMapOf<String, MetricVector>()
    val trackedFiles = LinkedHashSet<String>()
    val skippedFiles = LinkedHashSet<String>()
    val totalSteps = history.commits.size + (if (history.baselineHash != null) 1 else 0)
    var done = 0
    onProgress(0, totalSteps)

    suspend fun countAt(
        revision: String,
        path: String,
    ): MetricVector? {
        currentCoroutineContext().ensureActive()
        val text = readFile(revision, path)
        if (text == null) {
            skippedFiles.add(path)
            return null
        }
        val vector = countFile(path, text)
        if (vector == null) {
            skippedFiles.add(path)
            return null
        }
        trackedFiles.add(path)
        skippedFiles.remove(path)
        return vector
    }

    val points = mutableListOf<MetricTrendPoint>()
    val baselineHash = history.baselineHash
    if (baselineHash != null) {
        for (path in baselinePaths) {
            countAt(baselineHash, path)?.let { state[path] = it }
        }
        points +=
            MetricTrendPoint(
                hash = baselineHash,
                shortHash = history.baselineShortHash ?: baselineHash.take(7),
                subject = history.baselineSubject ?: "Baseline",
                author = "",
                timestampSeconds = history.baselineTimestampSeconds ?: 0L,
                isBaseline = true,
                totals = aggregateMetricVectors(state.values),
                changedFiles = emptyList(),
            )
        done++
        onProgress(done, totalSteps)
    }

    for (commit in history.commits) {
        currentCoroutineContext().ensureActive()
        for (change in commit.changes) {
            when (change.status) {
                CommitFileStatus.DELETED -> state.remove(change.path)
                CommitFileStatus.RENAMED -> {
                    change.oldPath?.let { state.remove(it) }
                    val vector = countAt(commit.hash, change.path)
                    if (vector != null) state[change.path] = vector else state.remove(change.path)
                }
                CommitFileStatus.ADDED, CommitFileStatus.MODIFIED -> {
                    val vector = countAt(commit.hash, change.path)
                    if (vector != null) state[change.path] = vector else state.remove(change.path)
                }
            }
        }
        points +=
            MetricTrendPoint(
                hash = commit.hash,
                shortHash = commit.shortHash,
                subject = commit.subject,
                author = commit.author,
                timestampSeconds = commit.timestampSeconds,
                isBaseline = false,
                totals = aggregateMetricVectors(state.values),
                changedFiles = commit.changes.map { it.path }.distinct(),
            )
        done++
        onProgress(done, totalSteps)
    }

    return MetricTrend(
        range = history.range,
        repository = history.repository,
        points = points,
        trackedFilesCount = trackedFiles.size,
        skippedFilesCount = skippedFiles.size,
        truncated = history.truncated,
    )
}

internal suspend fun loadMetricTrend(
    project: Project,
    repository: String,
    range: String,
    maxCommits: Int = DEFAULT_MAX_TREND_COMMITS,
    onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
): MetricTrend = loadMetricTrend(project, repository, range, maxCommits, emptyList(), onProgress)

internal suspend fun loadMetricTrend(
    project: Project,
    repository: String,
    range: String,
    maxCommits: Int,
    pathSpecs: List<String>,
    onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
): MetricTrend {
    val validated = validateCommitRange(range)
    val providers = ReviewDiffProvider.EP_NAME.extensionList
    val (provider, history) =
        withContext(Dispatchers.IO) {
            providers.firstNotNullOfOrNull { candidate ->
                candidate.commitRangeHistory(project, repository, validated, maxCommits, pathSpecs)?.let { candidate to it }
            }
        } ?: throw VcsException("The selected Git repository is unavailable. Enable the Git plugin and choose a repository.")

    val metrics = SemanticMetrics(project)
    val unsupportedExtensions = HashSet<String>()

    fun extensionOf(path: String): String? {
        val fileName = path.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        return fileName.substring(dot + 1).lowercase()
    }

    return computeMetricTrend(
        history = history,
        readFile = { revision, path ->
            if (!metrics.isPotentialSourceFile(path)) return@computeMetricTrend null
            val ext = extensionOf(path)
            if (ext != null && ext in unsupportedExtensions) return@computeMetricTrend null
            withContext(Dispatchers.IO) {
                provider.readFileAtRevision(project, repository, revision, path)
            }
        },
        countFile = { path, text ->
            val vector = smartReadAction(project) { metrics.countText(path, text) }
            if (vector == null && text.length <= SemanticMetrics.MAX_TEXT) {
                extensionOf(path)?.let { unsupportedExtensions.add(it) }
            }
            vector
        },
        onProgress = onProgress,
    )
}
