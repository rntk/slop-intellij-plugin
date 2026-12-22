package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.ui.notifyWorkbench
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

private val EXPORT_LOG = logger<CodeHeatmapView>()

private const val EXPORT_TITLE = "Code heatmap export"

/** The number of exported blocks and of the files they are in, for notifications. */
internal fun heatmapExportSummary(entries: List<HeatExportEntry>): String {
    val count = entries.size
    val files = entries.map { it.block.filePath }.distinct().size
    return "$count ${if (count == 1) "block" else "blocks"} in $files ${if (files == 1) "file" else "files"}"
}

/** Fills [menu] with copy and save actions for the matched blocks [exportProvider] returns at the time of the click. */
internal fun populateHeatmapExportMenu(
    menu: JPopupMenu,
    project: Project?,
    scope: () -> CoroutineScope,
    isDisposed: () -> Boolean,
    exportProvider: () -> Pair<List<HeatExportEntry>, HeatExportContext>,
) {
    fun export(
        format: HeatmapExportFormat,
        deliver: suspend (text: String, summary: String) -> String?,
    ) {
        val (entries, context) = exportProvider()
        scope().launch(Dispatchers.EDT) {
            runCatchingReported(EXPORT_LOG, "Could not export the code heatmap") {
                val text = withContext(Dispatchers.IO) { formatHeatmapExport(entries, format, context) }
                if (isDisposed()) null else deliver(text, heatmapExportSummary(entries))
            }.onSuccess { message ->
                if (!isDisposed() && message != null) notifyWorkbench(project, EXPORT_TITLE, message)
            }.onFailure {
                if (!isDisposed()) {
                    notifyWorkbench(project, EXPORT_TITLE, "Could not export the heatmap: ${describeFailure(it)}", NotificationType.ERROR)
                }
            }
        }
    }

    for (format in HeatmapExportFormat.entries) {
        menu.add(
            JMenuItem("Copy as ${format.label}", AllIcons.Actions.Copy).apply {
                addActionListener {
                    export(format) { text, summary ->
                        CopyPasteManager.getInstance().setContents(StringSelection(text))
                        "Copied $summary as ${format.label}."
                    }
                }
            },
        )
    }
    menu.addSeparator()
    for (format in HeatmapExportFormat.entries) {
        menu.add(
            JMenuItem("Save as ${format.label}…", AllIcons.Actions.MenuSaveall).apply {
                addActionListener {
                    export(format) { text, summary ->
                        val descriptor = FileSaverDescriptor("Export Code Heatmap", "Save as ${format.label}", format.extension)
                        val target =
                            FileChooserFactory
                                .getInstance()
                                .createSaveFileDialog(descriptor, project)
                                .save(suggestedHeatmapFileName(format)) ?: return@export null
                        if (isDisposed()) return@export null

                        suspend fun write() = withContext(Dispatchers.IO) { Files.writeString(target.file.toPath(), text) }
                        if (project == null) {
                            write()
                        } else {
                            withBackgroundProgress(project, "Exporting the code heatmap", cancellable = false) { write() }
                        }
                        "Saved $summary to ${target.file.name}."
                    }
                }
            },
        )
    }
}
