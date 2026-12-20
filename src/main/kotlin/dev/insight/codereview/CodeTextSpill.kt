package dev.insight.codereview

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.nio.file.Path

/** The project's [CodeTextStore] in the IDE's temporary folder; its files are deleted when the project closes. */
@Service(Service.Level.PROJECT)
internal class CodeTextSpill : Disposable {
    val store = CodeTextStore(Path.of(PathManager.getTempPath(), "insight-code-text"))

    override fun dispose() = store.close()

    companion object {
        fun store(project: Project): CodeTextStore = project.service<CodeTextSpill>().store
    }
}
