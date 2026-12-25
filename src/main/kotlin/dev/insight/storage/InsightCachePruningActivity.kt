package dev.insight.storage

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** Runs [InsightCachePruning] once per IDE session, when the first project opens. */
internal class InsightCachePruningActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (prunedThisSession.compareAndSet(false, true)) {
            val activeHashes =
                ProjectManager
                    .getInstance()
                    .openProjects
                    .asSequence()
                    .filter { !it.isDisposed }
                    .map { it.locationHash }
                    .toSet() + project.locationHash
            withContext(Dispatchers.IO) {
                InsightCachePruning.pruneSystemCaches(Path.of(PathManager.getSystemPath()), activeHashes)
            }
        }
    }

    private companion object {
        val prunedThisSession = AtomicBoolean(false)
    }
}
