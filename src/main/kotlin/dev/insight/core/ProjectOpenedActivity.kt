package dev.insight.core

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.startup.StartupManager
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Tracks post-startup completion per project without calling internal `StartupManager.runAfterOpened`. */
@Service(Service.Level.PROJECT)
internal class ProjectOpenedSignal(
    private val project: Project,
) {
    private val opened = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun markOpened() {
        if (!opened.compareAndSet(false, true)) return
        val pending = listeners.toList()
        listeners.clear()
        pending.forEach { it() }
    }

    fun runAfterOpened(
        parent: Disposable,
        action: () -> Unit,
    ) {
        if (opened.get() || StartupManager.getInstance(project).postStartupActivityPassed()) {
            opened.set(true)
            action()
            return
        }
        val listener = { action() }
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
        if ((opened.get() || StartupManager.getInstance(project).postStartupActivityPassed()) && listeners.remove(listener)) {
            opened.set(true)
            listener()
        }
    }
}

internal class ProjectOpenedActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        project.service<ProjectOpenedSignal>().markOpened()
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
