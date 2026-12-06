package dev.insight.knowledge.ide

import com.intellij.openapi.application.readAction
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.knowledge.KnowledgePartition
import dev.insight.knowledge.KnowledgePartitioner

/**
 * Partitions a review scope by directory: every directory in the scope that holds files directly becomes a partition of those
 * files, split into balanced chunks when it has more than [maxFilesPerPartition] (see [partitionFiles]). Scope entries are
 * project-relative files or directories; a directory is expanded to the text files below it that lie in project content,
 * leaving out excluded, generated, ignored and tooling directories (see [ProjectContentFilter]), binary and very large files. Entries that do
 * not exist are ignored.
 */
class DirectoryPartitioner(
    private val project: Project,
    private val maxFilesPerPartition: Int = 40,
) : KnowledgePartitioner {
    init {
        require(maxFilesPerPartition >= 1) { "maxFilesPerPartition must be at least 1" }
    }

    override suspend fun partitions(scope: List<String>): List<KnowledgePartition> =
        partitionFiles(readAction { expand(scope) }, maxFilesPerPartition)

    private fun expand(scope: List<String>): List<String> {
        val index = ProjectFileIndex.getInstance(project)
        val filter = ProjectContentFilter(project)
        val files = LinkedHashSet<String>()

        fun keep(file: VirtualFile): Boolean {
            if (file.isDirectory || !filter.accepts(file)) return false
            return !file.fileType.isBinary && file.length <= MAX_FILE_BYTES
        }
        for (entry in scope) {
            val root = ProjectPaths.find(project, entry) ?: continue
            if (!root.isDirectory) {
                if (keep(root)) files += ProjectPaths.relative(project, root)
                continue
            }
            if (!filter.accepts(root)) continue
            index.iterateContentUnderDirectory(root, { file ->
                ProgressManager.checkCanceled()
                if (!file.isDirectory && keep(file)) files += ProjectPaths.relative(project, file)
                files.size < MAX_FILES
            }) { file -> file == root || filter.accepts(file) }
        }
        return files.toList()
    }

    private companion object {
        const val MAX_FILES = 20_000
        const val MAX_FILE_BYTES = 2_000_000L
    }
}
