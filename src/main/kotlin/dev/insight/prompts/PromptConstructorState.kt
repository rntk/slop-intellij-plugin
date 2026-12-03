package dev.insight.prompts

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import dev.insight.storage.InsightPaths
import java.nio.file.Path
import java.util.EventListener

@Service(Service.Level.PROJECT)
@State(name = PromptConstructorState.STATE_NAME, storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class PromptConstructorState(private val project: Project) : SimplePersistentStateComponent<PromptConstructorState.State>(State()) {
    fun clear() {
        ApplicationManager.getApplication().assertIsDispatchThread()
        state.draft = ""
        state.libraryPath = ""
        notifyChanged()
    }

    /** The library folder: the chosen one, or the default while none is chosen (a blank path means default). */
    val libraryRoot: Path get() = state.libraryPath?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        ?: defaultLibraryPath(project.basePath)

    /**
     * Returns the library to the default if [path] is still the chosen one; false when the choice changed since [path] was read,
     * so the caller can ask the user to refresh. Nothing to forget counts as done.
     */
    fun forgetLibrary(path: String): Boolean {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (state.libraryPath.isNullOrBlank()) return true
        if (state.libraryPath != path) return false
        state.libraryPath = ""
        notifyChanged()
        return true
    }

    private fun notifyChanged() = project.messageBus.syncPublisher(RESET_TOPIC).stateReset()

    class State : BaseState() {
        var libraryPath by string("")
        var draft by string("")
    }

    fun interface ResetListener : EventListener {
        fun stateReset()
    }

    companion object {
        const val STATE_NAME = "InsightPromptConstructor"

        @Topic.ProjectLevel
        val RESET_TOPIC = Topic(ResetListener::class.java, Topic.BroadcastDirection.NONE)

        fun defaultLibraryPath(projectBasePath: String?): Path =
            InsightPaths.defaultPromptLibrary(Path.of(projectBasePath ?: System.getProperty("user.home")))
    }
}
