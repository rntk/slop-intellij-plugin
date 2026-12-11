package dev.insight.diff

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.Change
import java.nio.file.Path

enum class ReviewDiffMode(
    val title: String,
    val usesWorkingTree: Boolean,
) {
    LOCAL("Uncommitted changes", true),
    WORKING_TREE("Revision → working tree", true),
    REVISIONS("Branches / commits", false),
    MERGE_BASE("Branch changes (merge base)", false),
    ;

    override fun toString() = title
}

/** User input. Git integrations resolve names once before loading either side of the snapshot. */
data class ReviewDiffRequest(
    val mode: ReviewDiffMode = ReviewDiffMode.LOCAL,
    val repository: String? = null,
    val base: String = "HEAD",
    val target: String = "HEAD",
) {
    fun validated(): ReviewDiffRequest {
        if (mode == ReviewDiffMode.LOCAL) return ReviewDiffRequest()
        require(!repository.isNullOrBlank()) { "Choose a Git repository." }

        fun ref(
            value: String,
            label: String,
        ): String {
            val result = value.trim()
            require(result.isNotEmpty() && result.length <= 200 && result.none { it.isISOControl() }) {
                "$label must be a branch, tag or commit (1–200 characters)."
            }
            return result
        }
        return copy(base = ref(base, "Base"), target = if (mode.usesWorkingTree) "HEAD" else ref(target, "Target"))
    }

    /** What is compared, in a few words: "Uncommitted changes", "main → working tree", "merge-base(main, topic) → topic". */
    val label: String get() =
        when (mode) {
            ReviewDiffMode.LOCAL -> mode.title
            ReviewDiffMode.WORKING_TREE -> "$base → working tree"
            ReviewDiffMode.REVISIONS -> "$base → $target"
            ReviewDiffMode.MERGE_BASE -> "merge-base($base, $target) → $target"
        } +
            (
                repository
                    ?.trimEnd('/')
                    ?.substringAfterLast('/')
                    ?.takeIf { mode != ReviewDiffMode.LOCAL && it.isNotEmpty() }
                    ?.let { " · $it" }
                    ?: ""
            )
}

data class ReviewComparison(
    val request: ReviewDiffRequest = ReviewDiffRequest(),
    val baseRevision: String? = null,
    val targetRevision: String? = null,
    private val capturedLabels: Pair<String, String>? = null,
) {
    val beforeLabel: String get() =
        capturedLabels?.first ?: when (request.mode) {
            ReviewDiffMode.LOCAL -> "HEAD / VCS base"
            ReviewDiffMode.MERGE_BASE -> "merge-base(${request.base}, ${request.target}) · ${baseRevision?.take(12)}"
            else -> "${request.base} · ${baseRevision?.take(12)}"
        }
    val afterLabel: String get() =
        capturedLabels?.second
            ?: if (request.mode.usesWorkingTree) "Working tree" else "${request.target} · ${targetRevision?.take(12)}"
    val summary: String get() =
        if (capturedLabels == null &&
            request.mode == ReviewDiffMode.LOCAL
        ) {
            request.mode.title
        } else {
            "$beforeLabel → $afterLabel"
        }
}

data class ReviewRepository(
    val path: String,
    val refs: List<String>,
) {
    override fun toString() = path
}

/** Prefer the active file's innermost root, then the project root, then a deterministic fallback. */
internal fun preferredReviewRepository(
    repositories: List<ReviewRepository>,
    activeFile: String?,
    projectPath: String?,
): String? = preferredReviewRepository(repositories, activeFile, listOfNotNull(projectPath))

/** Prefer the active file's innermost root, then any root in [projectRoots], then a deterministic fallback. */
internal fun preferredReviewRepository(
    repositories: List<ReviewRepository>,
    activeFile: String?,
    projectRoots: Collection<String>,
): String? {
    fun containing(path: String?) =
        path?.let { candidate ->
            val child = runCatching { Path.of(candidate).normalize() }.getOrNull() ?: return@let null
            repositories
                .filter { repo -> runCatching { child.startsWith(Path.of(repo.path).normalize()) }.getOrDefault(false) }
                .maxByOrNull { it.path.length }
        }
    return (containing(activeFile) ?: projectRoots.firstNotNullOfOrNull(::containing) ?: repositories.firstOrNull())?.path
}

data class ReviewChanges
    @JvmOverloads
    constructor(
        val changes: Collection<Change>,
        val comparison: ReviewComparison,
        /** Null uses the IDE changelist. An empty collection means the provider found no untracked paths. */
        val untrackedPaths: Collection<FilePath>? = null,
    )

/** Optional VCS integration: the local review remains usable without the Git plugin. Methods run on IO. */
interface ReviewDiffProvider {
    suspend fun repositories(project: Project): List<ReviewRepository>

    fun changes(
        project: Project,
        request: ReviewDiffRequest,
    ): ReviewChanges?

    fun commitRangeHistory(
        project: Project,
        repository: String,
        range: String,
        maxCommits: Int = DEFAULT_MAX_TREND_COMMITS,
    ): CommitRangeHistory? = commitRangeHistory(project, repository, range, maxCommits, emptyList())

    fun commitRangeHistory(
        project: Project,
        repository: String,
        range: String,
        maxCommits: Int,
        pathSpecs: List<String>,
    ): CommitRangeHistory? = null

    fun readFileAtRevision(
        project: Project,
        repository: String,
        revision: String,
        path: String,
    ): String? = null

    companion object {
        val EP_NAME = ExtensionPointName.create<ReviewDiffProvider>("dev.insight.reviewDiffProvider")
    }
}
