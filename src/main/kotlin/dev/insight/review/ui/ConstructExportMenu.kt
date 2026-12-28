package dev.insight.review.ui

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
import dev.insight.review.constructs.ConstructExportContext
import dev.insight.review.constructs.ConstructExportEntry
import dev.insight.review.constructs.ConstructExportFormat
import dev.insight.review.constructs.formatConstructExport
import dev.insight.review.constructs.suggestedExportFileName
import dev.insight.ui.notifyWorkbench
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import javax.swing.JMenu
import javax.swing.JMenuItem

private val EXPORT_LOG = logger<ConstructsPage>()

internal fun populateConstructExportMenu(
    menu: JMenu,
    project: Project?,
    scope: () -> CoroutineScope,
    isDisposed: () -> Boolean,
    entriesProvider: () -> Pair<List<ConstructExportEntry>, ConstructExportContext>,
) = populateConstructExportMenu(
    addItem = menu::add,
    addSeparator = menu::addSeparator,
    project = project,
    scope = scope,
    isDisposed = isDisposed,
    entriesProvider = entriesProvider,
)

internal fun populateConstructExportMenu(
    addItem: (JMenuItem) -> JMenuItem,
    addSeparator: () -> Unit,
    project: Project?,
    scope: () -> CoroutineScope,
    isDisposed: () -> Boolean,
    entriesProvider: () -> Pair<List<ConstructExportEntry>, ConstructExportContext>,
) {
    for (format in ConstructExportFormat.entries) {
        addItem(
            JMenuItem("Copy as ${format.label}", AllIcons.Actions.Copy).apply {
                addActionListener {
                    val (entries, context) = entriesProvider()
                    val text = formatConstructExport(entries, format, context)
                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                    if (project != null) {
                        val count = entries.size
                        val fileCount = entries.map { it.file.path }.distinct().size
                        notifyWorkbench(
                            project,
                            "Constructs export",
                            "Copied $count ${if (count == 1) "occurrence" else "occurrences"} in " +
                                "$fileCount ${if (fileCount == 1) "file" else "files"} as ${format.label}.",
                        )
                    }
                }
            },
        )
    }
    addSeparator()
    for (format in ConstructExportFormat.entries) {
        addItem(
            JMenuItem("Save as ${format.label}…", AllIcons.Actions.MenuSaveall).apply {
                addActionListener {
                    val (entries, context) = entriesProvider()
                    val descriptor =
                        FileSaverDescriptor(
                            "Export Construct Locations",
                            "Save as ${format.label}",
                            format.extension,
                        )
                    val target =
                        FileChooserFactory
                            .getInstance()
                            .createSaveFileDialog(descriptor, project)
                            .save(suggestedExportFileName(format, context.topicLabel)) ?: return@addActionListener
                    val text = formatConstructExport(entries, format, context)
                    val count = entries.size
                    val fileCount = entries.map { it.file.path }.distinct().size
                    scope().launch(Dispatchers.EDT) {
                        runCatchingReported(EXPORT_LOG, "Could not export construct locations") {
                            if (project == null) {
                                withContext(Dispatchers.IO) { Files.writeString(target.file.toPath(), text) }
                            } else {
                                withBackgroundProgress(project, "Exporting construct locations", cancellable = false) {
                                    withContext(Dispatchers.IO) { Files.writeString(target.file.toPath(), text) }
                                }
                            }
                        }.onSuccess {
                            if (!isDisposed() && project != null) {
                                notifyWorkbench(
                                    project,
                                    "Constructs export",
                                    "Saved $count ${if (count == 1) "occurrence" else "occurrences"} in " +
                                        "$fileCount ${if (fileCount == 1) "file" else "files"} to ${target.file.name}.",
                                )
                            }
                        }.onFailure {
                            if (!isDisposed() && project != null) {
                                notifyWorkbench(
                                    project,
                                    "Constructs export",
                                    "Could not export locations: ${describeFailure(it)}",
                                    NotificationType.ERROR,
                                )
                            }
                        }
                    }
                }
            },
        )
    }
}
