package dev.insight.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@Service(Service.Level.PROJECT)
internal class ProjectUiCoroutineScope(
    val scope: CoroutineScope,
) : Disposable {
    override fun dispose() {}
}

/** The plugin's project-level parent disposable: use it instead of [Project], which must never be a parent disposable. */
internal fun projectDisposable(project: Project): Disposable = project.service<ProjectUiCoroutineScope>()

@Service(Service.Level.APP)
internal class ApplicationUiCoroutineScope(
    val scope: CoroutineScope,
)

/** Creates an EDT scope that the component can cancel on disposal. */
internal fun uiCoroutineScope(
    project: Project?,
    parent: CoroutineScope? = null,
): CoroutineScope {
    val owner = parent ?: project?.service<ProjectUiCoroutineScope>()?.scope ?: service<ApplicationUiCoroutineScope>().scope
    return owner.childSupervisorScope(Dispatchers.EDT)
}

/** Creates a supervisor child of this scope: cancelled with the parent, while cancelling it leaves the parent running. */
internal fun CoroutineScope.childSupervisorScope(context: CoroutineContext = EmptyCoroutineContext): CoroutineScope =
    CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]) + context)
