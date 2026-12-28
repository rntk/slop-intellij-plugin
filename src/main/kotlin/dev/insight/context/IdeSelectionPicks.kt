package dev.insight.context

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.ui.awt.RelativePoint
import dev.insight.InsightBundle
import dev.insight.agent.ProjectDataPaths
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.SourceSide
import dev.insight.core.ProjectPaths
import dev.insight.diff.reviewFilesOfChanges
import java.awt.Component

/** The most selected entries the picker lists as scopes of their own besides the whole selection. */
private const val MAX_ENTRY_SCOPES = 20

/** The most characters of a folder listing shown in a directory scope's preview. */
private const val MAX_LISTING_ENTRIES = 250

/** The scope of the project folder [directory], previewing its listing. */
internal fun projectDirectoryScope(
    project: Project,
    directory: VirtualFile,
): CodeContext {
    val path = ProjectPaths.relative(project, directory.path)
    val preview = directory.children.joinToString("\n", limit = MAX_LISTING_ENTRIES) { it.name + if (it.isDirectory) "/" else "" }
    return CodeContext(
        ContextScopeKind.DIRECTORY,
        "Directory ${path.ifEmpty { "." }}",
        path,
        directory.path,
        null,
        SourceSide.CURRENT,
        capContext(preview),
        files = emptyList(),
    )
}

/**
 * Picker scopes for several files and folders selected together, such as in the Project view: the whole selection as one
 * multi-file scope (folders expanded to their text files), then each entry on its own. Takes a read action.
 */
internal fun multiFilePick(
    project: Project,
    selection: List<VirtualFile>,
    sandbox: ProjectSandbox = ProjectSandbox(project),
): ContextPick? {
    val entries = selection.filter { it.isValid }.distinct()
    if (entries.isEmpty()) return null
    val files = projectTextFiles(project, entries, sandbox)
    val data = ContextData()
    val linked = files.map { LinkedFile(ProjectPaths.relative(project, it.path), it.path) }
    data.put(ContextKeys.LINKED_FILES, linked)
    val scopes = mutableListOf<CodeContext>()
    if (files.isNotEmpty()) {
        val label =
            if (entries.any { it.isDirectory }) {
                InsightBundle.message("context.scope.selected.entries", entries.size)
            } else {
                InsightBundle.message("context.scope.selected.files")
            }
        scopes +=
            CodeContext(
                ContextScopeKind.CHANGE,
                label,
                null,
                null,
                null,
                SourceSide.CURRENT,
                filesPreview(sandbox, linked.map { it.path }.zip(files)),
                files = linked.map { it.path },
                // The extra file past the limit makes exports note the omission; the preview states it up front.
                preview =
                    if (files.size > MAX_EXPORT_FILES) {
                        capContext(
                            "… more than $MAX_EXPORT_FILES files selected; only the first $MAX_EXPORT_FILES are used.\n\n" +
                                linked.take(MAX_EXPORT_FILES).joinToString("\n") { it.path },
                        )
                    } else {
                        null
                    },
            )
    }
    for (entry in entries.take(MAX_ENTRY_SCOPES)) {
        ProgressManager.checkCanceled()
        if (sandbox.locationDenial(entry) != null) continue
        scopes +=
            if (entry.isDirectory) {
                projectDirectoryScope(project, entry)
            } else {
                val text = textOf(sandbox, entry) ?: continue
                sourceFileScope(ProjectPaths.relative(project, entry.path), entry.path, text)
            }
    }
    return if (scopes.isEmpty()) null else ContextPick(ContextOrigin.OTHER, scopes, data, 0)
}

/**
 * Opens the picker for IDE VCS [changes], such as those selected in the Commit tool window or a commit of the Git log. Reads
 * the revisions under a cancellable background progress, then shows the picker over [owner] if it is still on screen.
 */
internal fun showChangesPicker(
    project: Project,
    changes: List<Change>,
    owner: Component,
    at: RelativePoint,
) {
    if (changes.isEmpty()) return
    object : Task.Backgroundable(project, InsightBundle.message("context.changes.reading"), true) {
        private var pick: ContextPick? = null

        override fun run(indicator: ProgressIndicator) {
            val files = reviewFilesOfChanges(project, changes)
            val lead = files.firstOrNull() ?: return
            val side = if (lead.status == "deleted") SourceSide.BEFORE else SourceSide.AFTER
            pick = reviewDiffPick(project, ContextOrigin.OTHER, lead, null, side, files.takeIf { it.size > 1 })
        }

        override fun onSuccess() {
            val ready = pick ?: return
            if (owner.isShowing) showContextPicker(project, ready, owner, at)
        }
    }.queue()
}

/**
 * The project text files at or under [entries], skipping ignored, excluded, binary, private Insight and sandbox-withheld files
 * (outside the project directory, behind symlinks that leave it, credentials). Stops after
 * [MAX_EXPORT_FILES] plus one, so a result longer than the limit tells consumers that files were left out.
 */
private fun projectTextFiles(
    project: Project,
    entries: List<VirtualFile>,
    sandbox: ProjectSandbox,
): List<VirtualFile> {
    val index = ProjectFileIndex.getInstance(project)
    val types = FileTypeRegistry.getInstance()
    val found = LinkedHashSet<VirtualFile>()
    val withheld = sandbox.locationDenials()
    for (entry in entries) {
        if (found.size > MAX_EXPORT_FILES) break
        if (!entry.isDirectory) {
            if (!entry.fileType.isBinary && withheld(entry) == null) found += entry
            continue
        }
        VfsUtilCore.visitChildrenRecursively(
            entry,
            object : VirtualFileVisitor<Unit>() {
                override fun visitFile(file: VirtualFile): Boolean {
                    ProgressManager.checkCanceled()
                    if (found.size > MAX_EXPORT_FILES) return false
                    if (withheld(file) != null) return false
                    if (file != entry && (types.isFileIgnored(file) || index.isExcluded(file) || ProjectDataPaths.isInternal(file))) {
                        return false
                    }
                    if (!file.isDirectory && !file.fileType.isBinary) found += file
                    return true
                }
            },
        )
    }
    return found.toList()
}

/** The files' starts as the scope's text, one block per file, read only until the text is full. */
private fun filesPreview(
    sandbox: ProjectSandbox,
    files: List<Pair<String, VirtualFile>>,
): String =
    buildString {
        for ((path, file) in files) {
            append("--- ").append(path).append(" ---\n")
            if (length >= MAX_CONTEXT_CHARS) {
                append("… (preview truncated)\n")
                break
            }
            val text = textOf(sandbox, file).orEmpty()
            if (length + text.length + 2 > MAX_CONTEXT_CHARS) {
                append(text, 0, (MAX_CONTEXT_CHARS - length).coerceIn(0, text.length))
                append("\n… (preview truncated)\n")
                break
            }
            append(text).append("\n\n")
        }
    }

/** [file]'s text, unsaved edits included; null when it is binary, has no document, or the [sandbox] withholds it. */
private fun textOf(
    sandbox: ProjectSandbox,
    file: VirtualFile,
): String? =
    if (file.fileType.isBinary || sandbox.locationDenial(file) != null) null else FileDocumentManager.getInstance().getDocument(file)?.text
