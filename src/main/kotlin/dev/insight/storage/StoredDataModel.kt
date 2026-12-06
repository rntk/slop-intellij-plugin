package dev.insight.storage

import com.intellij.openapi.diagnostic.logger
import dev.insight.InsightBundle
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val LOG = logger<StoredDataItem>()

internal enum class StorageScope(
    private val key: String,
) {
    CURRENT_PROJECT("storage.scope.current.project"),
    IDE_WIDE("storage.scope.ide.wide"),
    OTHER_PROJECT("storage.scope.other.project"),
    ;

    val label: String get() = InsightBundle.message(key)
}

internal enum class StorageKind(
    private val key: String,
) {
    /** Regenerable; eligible for "Clean caches". */
    CACHE("storage.kind.cache"),
    LOG("storage.kind.log"),

    /** Saved user work: deleting it cannot be undone. */
    SAVED_DATA("storage.kind.saved.data"),
    USER_FILES("storage.kind.user.files"),

    /** A remembered UI choice; deleting resets it to its default. */
    PREFERENCE("storage.kind.preference"),

    /** Configuration edited in Settings. */
    SETTINGS("storage.kind.settings"),
    ;

    val label: String get() = InsightBundle.message(key)
}

/**
 * Deletes or resets one stored item. It runs on the caller's dispatcher and switches to the EDT or IO as it needs; it
 * throws when the item could not be removed (for example [StorageContext.requireProject] when its project is gone).
 */
internal fun interface StorageDelete {
    suspend fun delete(context: StorageContext)
}

/** Another project an item belongs to, and whether that project was open in this IDE when scanned. */
internal data class OtherProjectRef(
    val hash: String,
    val openName: String?,
) {
    val isOpen: Boolean get() = openName != null
    val label: String get() =
        if (openName != null) {
            InsightBundle.message("storage.other.project.open", openName, hash)
        } else {
            InsightBundle.message("storage.other.project.closed", hash)
        }
}

/**
 * How the storage UI treats an item, derived from its kind, scope and owning project, never set per item:
 * regenerable caches are bulk-cleanable with a light confirmation, saved data and settings need a strong confirmation,
 * settings and logs link to Settings, and preferences are reset.
 */
internal data class StoragePolicy(
    val canDelete: Boolean,
    val bulkCleanable: Boolean,
    val strongConfirm: Boolean,
    val opensSettings: Boolean,
    val deleteLabel: String,
) {
    companion object {
        fun of(
            kind: StorageKind,
            deletable: Boolean,
            otherProject: OtherProjectRef? = null,
        ): StoragePolicy {
            val ownerOpen = otherProject?.isOpen == true
            val savedData = kind == StorageKind.SAVED_DATA || kind == StorageKind.USER_FILES
            // An open project owns its saved data live; it is deleted from that project's own Storage page.
            val canDelete = deletable && !(ownerOpen && savedData)
            return StoragePolicy(
                canDelete = canDelete,
                bulkCleanable = canDelete && kind == StorageKind.CACHE && !ownerOpen,
                strongConfirm = savedData || kind == StorageKind.SETTINGS || (kind == StorageKind.CACHE && ownerOpen),
                opensSettings = kind == StorageKind.SETTINGS || kind == StorageKind.LOG,
                deleteLabel =
                    InsightBundle.message(
                        when (kind) {
                            StorageKind.CACHE -> "storage.action.clear.cache"
                            StorageKind.LOG -> "storage.action.clear.log"
                            StorageKind.SAVED_DATA, StorageKind.USER_FILES -> "storage.action.delete"
                            StorageKind.PREFERENCE -> "storage.action.reset"
                            StorageKind.SETTINGS -> "storage.action.remove"
                        },
                    ),
            )
        }
    }
}

/** One inspectable and optionally deletable item in Insight Workbench's disk or settings storage. */
internal data class StoredDataItem(
    val id: String,
    val name: String,
    val scope: StorageScope,
    val kind: StorageKind,
    val sizeBytes: Long?,
    val itemCount: Int?,
    val lastModifiedMillis: Long?,
    val location: String,
    val diskPath: Path?,
    val description: String,
    val details: String,
    /** Null for a read-only item. */
    val delete: StorageDelete?,
    val otherProject: OtherProjectRef? = null,
) {
    val policy: StoragePolicy get() = StoragePolicy.of(kind, delete != null, otherProject)
    val canDelete: Boolean get() = policy.canDelete
    val isCleanableCache: Boolean get() = policy.bulkCleanable
    val requiresStrongConfirm: Boolean get() = policy.strongConfirm
    val opensSettings: Boolean get() = policy.opensSettings
    val deleteLabel: String get() = policy.deleteLabel

    // Identity is the id: the [delete] lambda has no meaningful equality, and a rescanned item is the same item.
    override fun equals(other: Any?): Boolean = this === other || (other is StoredDataItem && id == other.id)

    override fun hashCode(): Int = id.hashCode()
}

internal data class StorageSummary(
    val totalBytes: Long,
    val cacheBytes: Long,
    val logBytes: Long,
    val savedBytes: Long,
    val itemCount: Int,
    val cleanableCacheBytes: Long,
    val cleanableCacheCount: Int,
)

internal data class StorageDeleteFailure(
    val item: StoredDataItem,
    val message: String,
)

internal data class StorageDeleteResult(
    val deletedCount: Int,
    val failures: List<StorageDeleteFailure> = emptyList(),
)

/** Formats deletion failures into a concise banner message and optional multiline tooltip. */
internal fun formatStorageDeleteFailures(failures: List<StorageDeleteFailure>): Pair<String, String?>? {
    if (failures.isEmpty()) return null
    val first = failures.first()
    if (failures.size == 1) {
        return InsightBundle.message("storage.delete.failed.one", first.item.name, first.message) to null
    }
    val summary = InsightBundle.message("storage.delete.failed.many", failures.size, first.item.name, first.message)
    val tooltip = failures.joinToString("\n") { "• ${it.item.name}: ${it.message}" }
    return summary to tooltip
}

internal data class PathStats(
    val bytes: Long,
    val fileCount: Int,
    val lastModifiedMillis: Long?,
)

private val TIMESTAMP_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

internal fun formatByteSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return if (unit == 0) {
        "$bytes B"
    } else if (value >= 100.0) {
        String.format(Locale.US, "%.0f %s", value, units[unit])
    } else {
        String.format(Locale.US, "%.1f %s", value, units[unit])
    }
}

internal fun formatTimestamp(millis: Long?): String =
    if (millis == null || millis <= 0L) {
        InsightBundle.message("storage.details.unknown")
    } else {
        TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(millis))
    }

/**
 * The details text of an item: [lines] first, then the measured size and modification time of [stats], then [path].
 * Every item builds its details here so they read alike.
 */
internal fun storageDetails(
    stats: PathStats?,
    path: Any?,
    vararg lines: String,
): String =
    buildList {
        addAll(lines)
        if (stats != null) {
            add(InsightBundle.message("storage.details.size", formatByteSize(stats.bytes), stats.fileCount))
            add(InsightBundle.message("storage.details.modified", formatTimestamp(stats.lastModifiedMillis)))
        }
        if (path != null) add(InsightBundle.message("storage.details.path", path))
    }.joinToString("\n")

/** An item for the file or directory at [path], measured as [stats]. */
internal fun pathItem(
    id: String,
    name: String,
    scope: StorageScope,
    kind: StorageKind,
    path: Path,
    stats: PathStats,
    description: String,
    delete: StorageDelete?,
    otherProject: OtherProjectRef? = null,
    detailLines: List<String> = emptyList(),
): StoredDataItem =
    StoredDataItem(
        id = id,
        name = name,
        scope = scope,
        kind = kind,
        sizeBytes = stats.bytes,
        itemCount = stats.fileCount,
        lastModifiedMillis = stats.lastModifiedMillis,
        location = path.toString(),
        diskPath = path,
        description = description,
        details = storageDetails(stats, path, *detailLines.toTypedArray()),
        delete = delete,
        otherProject = otherProject,
    )

/** Measures regular files under [path] without following symbolic links. Returns null if [path] does not exist. */
internal fun measurePath(path: Path): PathStats? {
    if (!Files.exists(path)) return null
    if (Files.isRegularFile(path)) {
        val size =
            try {
                Files.size(path)
            } catch (e: IOException) {
                LOG.debug("Cannot stat $path", e)
                0L
            }
        return PathStats(size, 1, lastModified(path))
    }
    if (!Files.isDirectory(path)) return null
    var bytes = 0L
    var files = 0
    var newest: Long? = null
    try {
        Files.walkFileTree(
            path,
            emptySet(),
            Int.MAX_VALUE,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.isRegularFile) {
                        bytes += attrs.size()
                        files++
                        val mtime = attrs.lastModifiedTime().toMillis()
                        if (newest == null || mtime > newest!!) newest = mtime
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult {
                    LOG.debug("Cannot stat $file", exc)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    } catch (e: IOException) {
        LOG.debug("Cannot measure $path", e)
    }
    return PathStats(bytes, files, newest ?: lastModified(path))
}

private fun lastModified(path: Path): Long? =
    try {
        Files.getLastModifiedTime(path).toMillis()
    } catch (e: IOException) {
        LOG.debug("Cannot stat $path", e)
        null
    }

/** The entries of [directory], or none when it is missing or unreadable. */
internal fun listDirectory(directory: Path): List<Path> =
    try {
        if (Files.isDirectory(directory)) Files.list(directory).use { it.toList() } else emptyList()
    } catch (e: IOException) {
        LOG.debug("Cannot list $directory", e)
        emptyList()
    }

/** Resolves a strict descendant of the trusted root without crossing any links below that root. */
internal fun validateStoragePath(
    root: Path,
    path: Path,
): Path {
    val absoluteRoot = root.toAbsolutePath().normalize()
    val absolutePath = path.toAbsolutePath().normalize()
    if (absolutePath == absoluteRoot || !absolutePath.startsWith(absoluteRoot)) {
        throw IOException("Storage path is outside its cleanup directory: $path")
    }
    val realRoot = absoluteRoot.toRealPath()
    var resolved = realRoot
    for (component in absoluteRoot.relativize(absolutePath)) {
        resolved = resolved.resolve(component)
        val attrs =
            try {
                Files.readAttributes(resolved, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                continue
            }
        if (attrs.isSymbolicLink || !resolved.toRealPath().startsWith(realRoot)) {
            throw IOException("Storage cleanup cannot go through a linked path: $resolved")
        }
    }
    return resolved
}

/** Deletes [path] (recursively if a directory), then deletes [pruneEmptyParentDir] if it is now empty. */
internal fun deletePathTree(
    path: Path,
    pruneEmptyParentDir: Path? = null,
) {
    if (Files.exists(path, NOFOLLOW_LINKS)) {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            Files.walk(path).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        } else {
            Files.deleteIfExists(path)
        }
    }
    pruneEmptyParentDir?.let(::pruneEmptyDirectory)
}

internal fun pruneEmptyDirectory(directory: Path) {
    if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return
    val empty = Files.list(directory).use { it.findFirst().isEmpty }
    if (empty) Files.deleteIfExists(directory)
}

internal fun summarizeStorage(items: List<StoredDataItem>): StorageSummary {
    var total = 0L
    var cache = 0L
    var log = 0L
    var saved = 0L
    var cleanableBytes = 0L
    var cleanableCount = 0
    for (item in items) {
        val bytes = item.sizeBytes ?: 0L
        total += bytes
        when (item.kind) {
            StorageKind.CACHE -> cache += bytes
            StorageKind.LOG -> log += bytes
            StorageKind.SAVED_DATA, StorageKind.USER_FILES -> saved += bytes
            StorageKind.PREFERENCE, StorageKind.SETTINGS -> Unit
        }
        if (item.isCleanableCache) {
            cleanableBytes += bytes
            cleanableCount++
        }
    }
    return StorageSummary(
        totalBytes = total,
        cacheBytes = cache,
        logBytes = log,
        savedBytes = saved,
        itemCount = items.size,
        cleanableCacheBytes = cleanableBytes,
        cleanableCacheCount = cleanableCount,
    )
}
