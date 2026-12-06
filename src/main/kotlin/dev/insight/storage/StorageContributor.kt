package dev.insight.storage

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import dev.insight.InsightBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path
import javax.swing.SwingUtilities

/**
 * Reports one feature's stored data to the Storage page. Each feature registers its own contributor next to its store
 * (extension point `dev.insight.storageContributor`), so a new kind of data needs no change to [IdeStoredDataManager].
 *
 * [scan] runs on [Dispatchers.IO]: read IDE state with [StorageContext.onEdt], and do disk I/O directly. Each returned
 * item carries its own [StorageDelete].
 */
internal interface StorageContributor {
    suspend fun scan(context: StorageContext): List<StoredDataItem>

    companion object {
        val EP_NAME: ExtensionPointName<StorageContributor> = ExtensionPointName.create("dev.insight.storageContributor")
    }
}

/**
 * What scans and deletes run against: the project the Storage page belongs to (null when shown without one), the IDE
 * system directory, and the projects open in this IDE by location hash.
 */
internal class StorageContext(
    val project: Project?,
    val systemDir: Path,
    /** Open projects' names by location hash, captured when the context was created. */
    val openProjectsByHash: Map<String, String>,
    private val findOpenProject: (String) -> Project? = ::findOpenProjectByHash,
) {
    /** The project, unless there is none or it was disposed. */
    val liveProject: Project? get() = project?.takeUnless { it.isDisposed }

    /** The location hash of [liveProject]. */
    val projectHash: String? get() = liveProject?.locationHash

    /** The live project, or a failure the Storage page reports: data that needs its project is not removed without it. */
    fun requireProject(): Project = liveProject ?: throw IOException(InsightBundle.message("storage.error.project.unavailable"))

    /** A service of the live project; throws like [requireProject]. */
    inline fun <reified T : Any> projectService(): T = requireProject().service<T>()

    /** The project with location [hash] if it is open now (not as captured in [openProjectsByHash]). */
    fun openProject(hash: String): Project? = findOpenProject(hash)

    /** Runs [block] on the EDT, directly when already there. For state components and other EDT-only reads and writes. */
    suspend fun <T> onEdt(block: () -> T): T =
        if (SwingUtilities.isEventDispatchThread()) block() else withContext(Dispatchers.EDT) { block() }

    /** Refreshes the VFS above a deleted [path] so project views notice it; no-op without an application (plain tests). */
    fun refreshVfs(path: Path) {
        if (ApplicationManager.getApplication() == null) return
        val files = LocalFileSystem.getInstance()
        val ancestor = generateSequence(path) { it.parent }.firstNotNullOfOrNull(files::findFileByNioFile)
        if (ancestor != null) VfsUtil.markDirtyAndRefresh(true, true, true, ancestor)
    }

    companion object {
        /** A context for [project] with the IDE's system directory and open projects. */
        fun create(project: Project?): StorageContext =
            StorageContext(
                project = project,
                systemDir = InsightPaths.systemDir(),
                openProjectsByHash =
                    ProjectManager
                        .getInstance()
                        .openProjects
                        .filter { !it.isDisposed }
                        .associate { it.locationHash to it.name },
            )

        private fun findOpenProjectByHash(hash: String): Project? =
            ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed && it.locationHash == hash }
    }
}
