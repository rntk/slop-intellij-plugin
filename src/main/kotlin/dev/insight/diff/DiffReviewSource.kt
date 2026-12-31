package dev.insight.diff

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import java.nio.file.Path
import java.util.IdentityHashMap

enum class ReviewDiffMode(
    val title: String,
    val usesWorkingTree: Boolean,
    /** Describes the comparison beside its title on the Start page. */
    val hint: String,
) {
    LOCAL("Uncommitted changes", true, "Tracked changes and the untracked files you choose"),
    WORKING_TREE("Revision → working tree", true, "Everything since a revision, with unsaved edits"),
    REVISIONS("Two revisions", false, "One branch, tag or commit directly against another"),
    MERGE_BASE("Branch changes", false, "What a branch adds since it left its base"),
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
        val commits: ComparisonCommits = ComparisonCommits.EMPTY,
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

    /**
     * Size in bytes of [revision]'s content, found without reading it (for Git, `cat-file -s`); null when this provider does
     * not own the revision or cannot tell. Lets callers skip a revision over their text cap before loading it onto the heap.
     */
    fun revisionSize(
        project: Project,
        revision: ContentRevision,
    ): Long? = null

    /**
     * Sizes in bytes of [revisions]' contents, found without reading them (for Git, one `cat-file --batch-check` per
     * repository). Keys are the exact [ContentRevision] instances this provider could measure.
     */
    fun revisionSizes(
        project: Project,
        revisions: Collection<ContentRevision>,
    ): Map<ContentRevision, Long> =
        IdentityHashMap<ContentRevision, Long>().apply {
            for (revision in revisions) {
                revisionSize(project, revision)?.let { put(revision, it) }
            }
        }

    companion object {
        val EP_NAME = ExtensionPointName.create<ReviewDiffProvider>("dev.insight.reviewDiffProvider")
    }
}

/**
 * Sizes in bytes of non-working-tree [revisions], queried in batches across [ReviewDiffProvider] extensions.
 * Keys are exact [ContentRevision] instances that a provider could measure.
 */
internal fun revisionSizes(
    project: Project,
    revisions: Collection<ContentRevision>,
): Map<ContentRevision, Long> {
    val pending = revisions.filter { it !is CurrentContentRevision }
    if (pending.isEmpty()) return emptyMap()
    val result = IdentityHashMap<ContentRevision, Long>()
    for (provider in ReviewDiffProvider.EP_NAME.extensionList) {
        val unresolved = pending.filter { it !in result }
        if (unresolved.isEmpty()) break
        result.putAll(provider.revisionSizes(project, unresolved))
    }
    return result
}

/**
 * The size in bytes above which content is skipped unread when at most [chars] characters are kept: no supported encoding
 * needs more than four bytes per character. Smaller content is decoded and checked against [chars] itself.
 */
internal fun maxBytes(chars: Int): Long = chars * 4L

/**
 * Whether [revision] is known to exceed [limit] bytes, checked without reading it: the VFS length of a working-tree revision,
 * otherwise the size from [sizes] (when provided) or the first [ReviewDiffProvider] that knows it. False when no size is
 * available, so callers still read the content and apply their own cap.
 */
internal fun revisionExceeds(
    project: Project,
    revision: ContentRevision,
    limit: Long,
    sizes: Map<ContentRevision, Long>? = null,
): Boolean {
    if (revision is CurrentContentRevision) {
        revision.file.virtualFile?.let { return it.length > limit }
    }
    val size =
        if (sizes != null) {
            sizes[revision]
        } else {
            ReviewDiffProvider.EP_NAME.extensionList.firstNotNullOfOrNull { it.revisionSize(project, revision) }
        } ?: return false
    return size > limit
}
