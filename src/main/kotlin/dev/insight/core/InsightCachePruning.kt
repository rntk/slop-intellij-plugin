package dev.insight.core

import com.intellij.openapi.diagnostic.logger
import dev.insight.review.ReviewDiskCache
import dev.insight.storage.InsightPaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.name

/**
 * Removes regenerable per-project caches under the IDE system directory for projects that are not open and whose cache
 * has not been touched for [DEFAULT_MAX_AGE]. Only caches are removed (paths from [InsightPaths]): the review cache under
 * `insight/<location hash>/review-cache`, Deep topics under `insight/<location hash>/deep-topics`, and the enrichment
 * files `insight-enrichment/<location hash>(-report).json`.
 * Saved canvas sessions and other user data in `insight/<location hash>` are kept; the hash directory is deleted only
 * once it is empty. Pruning only deletes and never creates files. Review marks an older version kept in a pruned review
 * cache are lost, as before marks moved to workspace state: the closed project's workspace state is not loaded to import them.
 */
internal object InsightCachePruning {
    val DEFAULT_MAX_AGE: Duration = Duration.ofDays(30)
    private val log = logger<InsightCachePruning>()

    /** Prunes caches under [systemDir] of every project hash not in [activeHashes]. Blocking IO; call off the EDT. */
    fun pruneSystemCaches(
        systemDir: Path,
        activeHashes: Set<String>,
        maxAge: Duration = DEFAULT_MAX_AGE,
        now: Instant = Instant.now(),
    ) {
        val cutoff = now.minus(maxAge)
        val insight = InsightPaths.projectsRoot(systemDir)
        for (projectDir in children(insight).filter { Files.isDirectory(it, NOFOLLOW_LINKS) && it.name !in activeHashes }) {
            val cache = InsightPaths.reviewCacheDir(systemDir, projectDir.name)
            if (Files.isDirectory(cache, NOFOLLOW_LINKS) && lastModified(cache) < cutoff) deleteTree(cache)
            val deepTopics = InsightPaths.deepTopicsDir(systemDir, projectDir.name)
            if (Files.isDirectory(deepTopics, NOFOLLOW_LINKS) && lastModified(deepTopics) < cutoff) deleteTree(deepTopics)
            if (children(projectDir).isEmpty()) delete(projectDir)
        }
        for (file in children(InsightPaths.enrichmentRoot(systemDir)).filter { Files.isRegularFile(it) }) {
            val hash = InsightPaths.enrichmentProjectHash(file.name) ?: continue
            if (hash !in activeHashes && lastModified(file) < cutoff) delete(file)
        }
    }

    private fun children(dir: Path): List<Path> =
        try {
            if (Files.isDirectory(dir, NOFOLLOW_LINKS)) Files.list(dir).use { it.toList() } else emptyList()
        } catch (e: IOException) {
            log.debug("Cannot list $dir", e)
            emptyList()
        }

    /**
     * The newest modification time of the files in [path], so a cache that is still being written to is never old.
     * Directories count only when they hold no file, since removing an entry also touches them.
     */
    private fun lastModified(path: Path): Instant =
        try {
            Files.walk(path).use { paths ->
                paths
                    .filter { Files.isRegularFile(it) }
                    .map { Files.getLastModifiedTime(it).toInstant() }
                    .reduce { a, b -> maxOf(a, b) }
                    .orElseGet { Files.getLastModifiedTime(path).toInstant() }
            }
        } catch (e: Exception) {
            log.debug("Cannot read modification times of $path", e)
            Instant.MAX
        }

    private fun deleteTree(dir: Path) {
        try {
            ReviewDiskCache.clearDirectory(dir)
        } catch (e: IOException) {
            log.debug("Cannot delete $dir", e)
        }
    }

    private fun delete(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (e: IOException) {
            log.debug("Cannot delete $path", e)
        }
    }
}
