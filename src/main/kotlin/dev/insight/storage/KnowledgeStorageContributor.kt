package dev.insight.storage

import dev.insight.InsightBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path

/** Leftover `.insight/knowledge` data of earlier versions, which users can still delete. */
internal class KnowledgeStorageContributor : StorageContributor {
    override suspend fun scan(context: StorageContext): List<StoredDataItem> {
        val project = context.liveProject ?: return emptyList()
        val root = project.basePath?.let(Path::of) ?: return emptyList()
        val directory = InsightPaths.projectLocalDir(root).resolve(InsightPaths.KNOWLEDGE)
        val stats = measurePath(directory) ?: return emptyList()
        return listOf(
            pathItem(
                id = "current:knowledge-base",
                name = InsightBundle.message("storage.knowledge.name"),
                scope = StorageScope.CURRENT_PROJECT,
                kind = StorageKind.SAVED_DATA,
                path = directory,
                stats = stats,
                description = InsightBundle.message("storage.knowledge.description"),
                delete =
                    StorageDelete { context ->
                        val owner = context.requireProject()
                        val projectRoot =
                            Path.of(
                                owner.basePath ?: throw IOException(InsightBundle.message("storage.error.project.unavailable")),
                            )
                        withContext(Dispatchers.IO) {
                            val path = validateStoragePath(projectRoot, directory)
                            deletePathTree(path, pruneEmptyParentDir = path.parent.takeIf(InsightPaths::isProjectLocalDir))
                            context.refreshVfs(directory)
                        }
                    },
            ),
        )
    }
}
