package dev.insight.canvas

import dev.insight.InsightBundle
import dev.insight.storage.InsightPaths
import dev.insight.storage.StorageContext
import dev.insight.storage.StorageContributor
import dev.insight.storage.StorageDelete
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StoredDataItem
import dev.insight.storage.deletePathTree
import dev.insight.storage.measurePath
import dev.insight.storage.pathItem
import dev.insight.storage.storageDetails
import dev.insight.storage.validateStoragePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path

/** The current project's saved canvas sessions, plus the legacy project-local sessions and boards. */
internal class CanvasStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val project = context.liveProject ?: return emptyList()
        val store = CanvasSessionStore.forProject(project) ?: return emptyList()
        return store.list().mapNotNull { entry -> sessionItem(store, entry) } +
            project.basePath?.let { legacyItems(Path.of(it)) }.orEmpty()
    }

    private fun sessionItem(
        store: CanvasSessionStore,
        entry: CanvasSessionEntry,
    ): StoredDataItem? {
        val file = store.file(entry.id) ?: return null
        val stats = measurePath(file)
        return StoredDataItem(
            id = "current:canvas-session:${entry.id}",
            name = InsightBundle.message("storage.canvas.session.name", entry.title.ifBlank { entry.rootPath }),
            scope = StorageScope.CURRENT_PROJECT,
            kind = StorageKind.SAVED_DATA,
            sizeBytes = stats?.bytes ?: 0L,
            itemCount = entry.cards,
            lastModifiedMillis = entry.updated.takeIf { it > 0L } ?: stats?.lastModifiedMillis,
            location = file.toString(),
            diskPath = file,
            description = InsightBundle.message("storage.canvas.session.description", entry.rootPath, entry.cards),
            details =
                storageDetails(
                    stats,
                    file,
                    InsightBundle.message("storage.canvas.session.details.title", entry.title),
                    InsightBundle.message("storage.canvas.session.details.root", entry.rootPath),
                    InsightBundle.message("storage.canvas.session.details.cards", entry.cards),
                ),
            delete =
                StorageDelete { context ->
                    deleteCanvasSession(context.requireProject(), entry.id).failureMessage?.let { throw IOException(it) }
                },
        )
    }

    private fun legacyItems(projectRoot: Path): List<StoredDataItem> =
        listOf(
            Triple("legacy:canvas-sessions", InsightPaths.legacyCanvasSessionsDir(projectRoot), "storage.legacy.description"),
            Triple("legacy:boards", InsightPaths.legacyBoardsDir(projectRoot), "storage.canvas.legacy.boards.description"),
        ).mapNotNull { (id, dir, descriptionKey) ->
            val stats = measurePath(dir) ?: return@mapNotNull null
            pathItem(
                id = id,
                name = InsightBundle.message("storage.legacy.name", projectRoot.relativize(dir)),
                scope = StorageScope.CURRENT_PROJECT,
                kind = StorageKind.SAVED_DATA,
                path = dir,
                stats = stats,
                description = InsightBundle.message(descriptionKey),
                delete =
                    StorageDelete { context ->
                        withContext(Dispatchers.IO) {
                            val path = validateStoragePath(projectRoot, dir)
                            deletePathTree(path, pruneEmptyParentDir = path.parent.takeIf(InsightPaths::isProjectLocalDir))
                            context.refreshVfs(dir)
                        }
                    },
            )
        }
}
