package dev.insight.storage

import com.intellij.openapi.components.service
import dev.insight.InsightBundle
import dev.insight.codereview.DeepTopicsIndex
import dev.insight.enrichment.EnrichmentService
import dev.insight.review.ReviewDiskCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** Other projects' data under the IDE system directory: everything stored per location hash except the current project's. */
internal class OtherProjectsStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> =
        scanOtherProjectsDiskData(context.systemDir, context.projectHash, context.openProjectsByHash)
}

/**
 * Scans the system directory for other projects' Insight caches and data. Pure disk scanning, so it runs in plain tests;
 * the current project's data is reported by the features' own contributors.
 */
internal fun scanOtherProjectsDiskData(
    systemDir: Path,
    currentLocationHash: String?,
    openProjectsByHash: Map<String, String>,
): List<StoredDataItem> {
    val insightRoot = InsightPaths.projectsRoot(systemDir)
    val enrichmentRoot = InsightPaths.enrichmentRoot(systemDir)
    val hashes = linkedSetOf<String>()
    listDirectory(insightRoot).filter { it.isDirectory() }.forEach { hashes += it.name }
    listDirectory(enrichmentRoot)
        .filter { Files.isRegularFile(it) }
        .mapNotNullTo(hashes) { InsightPaths.enrichmentProjectHash(it.name) }
    currentLocationHash?.let(hashes::remove)

    val result = mutableListOf<StoredDataItem>()
    for (hash in hashes.sorted()) {
        val owner = OtherProjectRef(hash, openProjectsByHash[hash])
        val projectDir = InsightPaths.projectDir(systemDir, hash).takeIf { Files.isDirectory(it) }
        result += listOfNotNull(projectCacheItem(systemDir, owner, projectDir), canvasSessionsItem(systemDir, owner, projectDir))
        if (projectDir != null) result += extraDataItems(systemDir, owner, projectDir)
    }
    return result
}

private fun projectCacheItem(
    systemDir: Path,
    owner: OtherProjectRef,
    projectDir: Path?,
): StoredDataItem? {
    val hash = owner.hash
    val reviewCacheDir = InsightPaths.reviewCacheDir(systemDir, hash).takeIf { projectDir != null && Files.exists(it) }
    val deepTopicsDir = InsightPaths.deepTopicsDir(systemDir, hash).takeIf { projectDir != null && Files.exists(it) }
    val enrichmentFile = InsightPaths.enrichmentCacheFile(systemDir, hash).takeIf { Files.isRegularFile(it) }
    val reportFile = InsightPaths.enrichmentReportFile(systemDir, hash).takeIf { Files.isRegularFile(it) }
    val paths = listOfNotNull(reviewCacheDir, deepTopicsDir, enrichmentFile, reportFile)
    val stats = paths.mapNotNull(::measurePath).takeIf { it.isNotEmpty() } ?: return null
    val total = PathStats(stats.sumOf { it.bytes }, stats.sumOf { it.fileCount }, stats.mapNotNull { it.lastModifiedMillis }.maxOrNull())
    val location = paths.first()
    return StoredDataItem(
        id = "other-project-cache:$hash",
        name = InsightBundle.message("storage.other.cache.name", owner.label),
        scope = StorageScope.OTHER_PROJECT,
        kind = StorageKind.CACHE,
        sizeBytes = total.bytes,
        itemCount = total.fileCount,
        lastModifiedMillis = total.lastModifiedMillis,
        location = location.toString(),
        diskPath = location,
        description = InsightBundle.message("storage.other.cache.description"),
        details =
            storageDetails(
                total,
                null,
                InsightBundle.message("storage.details.project", owner.label),
                InsightBundle.message(if (owner.isOpen) "storage.other.status.open" else "storage.other.status.closed"),
            ) + "\n" + InsightBundle.message("storage.details.paths") + "\n" + paths.joinToString("\n"),
        delete =
            StorageDelete { context ->
                withContext(Dispatchers.IO) {
                    // A project opened since the scan has these caches loaded; clear them through its live stores.
                    val live = context.openProject(hash)
                    reviewCacheDir?.let { dir ->
                        val path = validateStoragePath(systemDir, dir)
                        if (live != null) ReviewDiskCache.forProject(live).clear() else ReviewDiskCache.clearDirectory(path)
                    }
                    deepTopicsDir?.let { dir ->
                        val path = validateStoragePath(systemDir, dir)
                        if (live != null) live.service<DeepTopicsIndex>().clear() else ReviewDiskCache.clearDirectory(path)
                    }
                    enrichmentFile?.let { file ->
                        val path = validateStoragePath(systemDir, file)
                        if (live != null) live.service<EnrichmentService>().clearCache() else Files.deleteIfExists(path)
                    }
                    reportFile?.let { file ->
                        val path = validateStoragePath(systemDir, file)
                        if (live != null) live.service<EnrichmentService>().deleteReport() else Files.deleteIfExists(path)
                    }
                    projectDir?.let { pruneEmptyDirectory(validateStoragePath(systemDir, it)) }
                }
            },
        otherProject = owner,
    )
}

private fun canvasSessionsItem(
    systemDir: Path,
    owner: OtherProjectRef,
    projectDir: Path?,
): StoredDataItem? {
    if (projectDir == null) return null
    val sessionsDir = InsightPaths.canvasSessionsDir(systemDir, owner.hash)
    val stats = measurePath(sessionsDir) ?: return null
    return pathItem(
        id = "other-project-sessions:${owner.hash}",
        name = InsightBundle.message("storage.other.sessions.name", owner.label),
        scope = StorageScope.OTHER_PROJECT,
        kind = StorageKind.SAVED_DATA,
        path = sessionsDir,
        stats = stats,
        description =
            InsightBundle.message(
                if (owner.isOpen) "storage.other.sessions.description.open" else "storage.other.sessions.description",
            ),
        delete =
            StorageDelete { context ->
                withContext(Dispatchers.IO) {
                    val path = validateStoragePath(systemDir, sessionsDir)
                    if (context.openProject(owner.hash) != null) {
                        throw IOException(InsightBundle.message("storage.other.sessions.description.open"))
                    }
                    deletePathTree(path, pruneEmptyParentDir = path.parent)
                    context.refreshVfs(sessionsDir)
                }
            },
        otherProject = owner,
        detailLines = listOf(InsightBundle.message("storage.details.project", owner.label)),
    )
}

private fun extraDataItems(
    systemDir: Path,
    owner: OtherProjectRef,
    projectDir: Path,
): List<StoredDataItem> =
    listDirectory(projectDir)
        .filter { it.name != InsightPaths.REVIEW_CACHE && it.name != InsightPaths.DEEP_TOPICS && it.name != InsightPaths.CANVAS_SESSIONS }
        .sortedBy { it.name }
        .mapNotNull { extra ->
            val stats = measurePath(extra) ?: return@mapNotNull null
            pathItem(
                id = "other-project-extra:${owner.hash}:${extra.name}",
                name = InsightBundle.message("storage.other.extra.name", extra.name, owner.label),
                scope = StorageScope.OTHER_PROJECT,
                kind = StorageKind.SAVED_DATA,
                path = extra,
                stats = stats,
                description = InsightBundle.message("storage.other.extra.description", extra.name),
                delete =
                    StorageDelete { context ->
                        withContext(Dispatchers.IO) {
                            val path = validateStoragePath(systemDir, extra)
                            deletePathTree(path, pruneEmptyParentDir = validateStoragePath(systemDir, projectDir))
                            context.refreshVfs(extra)
                        }
                    },
                otherProject = owner,
                detailLines = listOf(InsightBundle.message("storage.details.project", owner.label)),
            )
        }
