package dev.insight.ui

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Path

/** Puts [text] on the clipboard. */
internal fun copyText(text: String) {
    CopyPasteManager.getInstance().setContents(StringSelection(text))
}

/** Asks where to save a `.[extension]` file named [fileName] by default; null when the user cancels. Call on the EDT. */
internal fun chooseExportFile(
    project: Project?,
    title: String,
    description: String,
    extension: String,
    fileName: String,
): Path? =
    FileChooserFactory
        .getInstance()
        .createSaveFileDialog(FileSaverDescriptor(title, description, extension), project)
        .save(fileName)
        ?.file
        ?.toPath()

/**
 * Writes [text] to [target] off the EDT, under background progress when there is a [project], then tells the user in a
 * notification titled [title]: [saved] on success, or the failure.
 */
internal fun writeExportFile(
    project: Project?,
    log: Logger,
    title: String,
    target: Path,
    text: String,
    saved: String,
) {
    suspend fun write() = withContext(Dispatchers.IO) { Files.writeString(target, text) }
    val scope = project?.service<ProjectUiCoroutineScope>()?.scope ?: service<ApplicationUiCoroutineScope>().scope
    scope.launch(Dispatchers.EDT) {
        runCatchingReported(log, "Could not save $target") {
            if (project == null) write() else withBackgroundProgress(project, "Saving ${target.fileName}", cancellable = false) { write() }
        }.onSuccess {
            notifyWorkbench(project, title, saved)
        }.onFailure {
            notifyWorkbench(project, title, "Could not save ${target.fileName}: ${describeFailure(it)}", NotificationType.ERROR)
        }
    }
}
