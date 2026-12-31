package dev.insight.review

import dev.insight.InsightBundle
import dev.insight.review.safety.SafetyTriageStore
import dev.insight.storage.InsightPaths
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.clearDirectory
import dev.insight.storage.measurePath
import dev.insight.storage.pathItem
import dev.insight.storage.pruneEmptyDirectory
import dev.insight.storage.validateStoragePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path

/** The current project's review cache, legacy project-local review caches, reviewed-file marks and safety triage. */
internal class ReviewStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val project = context.liveProject ?: return emptyList()
        val marks = project.getService(ReviewedMarkStore::class.java).summary()
        val triage = project.getService(SafetyTriageStore::class.java).summary()
        return listOfNotNull(reviewCacheItem(context.systemDir, project.locationHash), marksItem(marks), triageItem(triage)) +
            project.basePath?.let { legacyCacheItems(Path.of(it)) }.orEmpty()
    }

    private fun reviewCacheItem(
        systemDir: Path,
        hash: String,
    ): StoredDataItem? {
        val dir = InsightPaths.reviewCacheDir(systemDir, hash)
        val stats = measurePath(dir) ?: return null
        return pathItem(
            id = "current:review-cache",
            name = InsightBundle.message("storage.review.cache.name"),
            scope = StorageScope.CURRENT_PROJECT,
            kind = StorageKind.CACHE,
            path = dir,
            stats = stats,
            description = InsightBundle.message("storage.review.cache.description"),
            delete =
                StorageDelete { context ->
                    val cache = ReviewDiskCache.forProject(context.requireProject())
                    withContext(Dispatchers.IO) { cache.clear() }
                },
        )
    }

    private fun marksItem(summary: ReviewedMarkStore.Summary): StoredDataItem? {
        if (summary.scopes == 0 && summary.marks == 0) return null
        return StoredDataItem(
            id = "current:reviewed-marks",
            name = InsightBundle.message("storage.review.marks.name"),
            scope = StorageScope.CURRENT_PROJECT,
            kind = StorageKind.SAVED_DATA,
            sizeBytes = null,
            itemCount = summary.marks,
            lastModifiedMillis = null,
            location = InsightBundle.message("storage.location.workspace", ReviewedMarkStore.STATE_NAME),
            diskPath = null,
            description = InsightBundle.message("storage.review.marks.description", summary.scopes),
            details = InsightBundle.message("storage.review.marks.details", summary.scopes, summary.marks),
            delete =
                StorageDelete { context ->
                    val store = context.projectService<ReviewedMarkStore>()
                    context.onEdt { store.clear() }
                },
        )
    }

    private fun triageItem(summary: SafetyTriageStore.Summary): StoredDataItem? {
        if (summary.dismissed == 0) return null
        return StoredDataItem(
            id = "current:safety-triage",
            name = "Dismissed safety findings",
            scope = StorageScope.CURRENT_PROJECT,
            kind = StorageKind.SAVED_DATA,
            sizeBytes = null,
            itemCount = summary.dismissed,
            lastModifiedMillis = summary.lastModifiedMillis,
            location = InsightBundle.message("storage.location.workspace", SafetyTriageStore.STATE_NAME),
            diskPath = null,
            description = "Findings dismissed in Safety views. Clearing reopens them.",
            details =
                "Stored in IDE project workspace state (.idea/workspace.xml).\n" +
                    "Dismissed: ${summary.dismissed}\nWith a reason: ${summary.withReason}",
            delete =
                StorageDelete { context ->
                    val store = context.projectService<SafetyTriageStore>()
                    context.onEdt { store.clear() }
                },
        )
    }

    /** Review caches older versions kept inside the project; the plugin never read marks from them, so nothing is imported. */
    private fun legacyCacheItems(projectRoot: Path): List<StoredDataItem> =
        listOf(
            "legacy:review-cache" to InsightPaths.legacyReviewCacheDir(projectRoot),
            "legacy:dot-review-cache" to InsightPaths.legacyDotReviewCacheDir(projectRoot),
        ).mapNotNull { (id, dir) ->
            val stats = measurePath(dir) ?: return@mapNotNull null
            pathItem(
                id = id,
                name = InsightBundle.message("storage.review.legacy.cache.name", projectRoot.relativize(dir)),
                scope = StorageScope.CURRENT_PROJECT,
                kind = StorageKind.CACHE,
                path = dir,
                stats = stats,
                description = InsightBundle.message("storage.legacy.description"),
                delete =
                    StorageDelete { context ->
                        withContext(Dispatchers.IO) {
                            val path = validateStoragePath(projectRoot, dir)
                            clearDirectory(path)
                            path.parent.takeIf(InsightPaths::isProjectLocalDir)?.let(::pruneEmptyDirectory)
                            context.refreshVfs(dir)
                        }
                    },
            )
        }
}
