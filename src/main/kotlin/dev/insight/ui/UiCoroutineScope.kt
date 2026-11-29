package dev.insight.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

@Service(Service.Level.PROJECT)
internal class ProjectUiCoroutineScope(val scope: CoroutineScope)

@Service(Service.Level.APP)
internal class ApplicationUiCoroutineScope(val scope: CoroutineScope)

/** Creates an EDT scope that the component can cancel on disposal. */
internal fun uiCoroutineScope(project: Project?, parent: CoroutineScope? = null): CoroutineScope {
    val owner = parent ?: project?.service<ProjectUiCoroutineScope>()?.scope ?: service<ApplicationUiCoroutineScope>().scope
    val context = owner.coroutineContext
    return CoroutineScope(context + SupervisorJob(context[Job]) + Dispatchers.EDT)
}
