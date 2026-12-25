package dev.insight.context.actions

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.util.concurrency.AppExecutorUtil
import dev.insight.InsightBundle
import dev.insight.agent.ProjectDataPaths
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.SourceSide
import dev.insight.agent.findSourceFile
import dev.insight.context.CAPTURED_SOURCES
import dev.insight.context.CodeContext
import dev.insight.context.ContextAction
import dev.insight.context.ContextExport
import dev.insight.context.ContextKeys
import dev.insight.context.ContextRequest
import dev.insight.context.ContextScopeKind
import dev.insight.context.MAX_EXPORT_CHARS
import dev.insight.context.MAX_EXPORT_FILES
import dev.insight.context.REVIEW_CONTEXT_FILES
import dev.insight.context.SUMMARY_SOURCE_TEXT
import dev.insight.context.hasReferences
import dev.insight.context.isCappedText
import dev.insight.context.location
import dev.insight.context.patchHunks
import dev.insight.context.relatedSummaries
import dev.insight.context.sliceLines
import dev.insight.context.suggestedContextFileName
import dev.insight.context.toMarkdown
import dev.insight.context.toReferences
import dev.insight.core.codeScopeRoots
import dev.insight.model.ReviewFile
import dev.insight.ui.chooseExportFile
import dev.insight.ui.copyText
import dev.insight.ui.projectDisposable
import dev.insight.ui.writeExportFile
import java.io.IOException
import java.util.concurrent.Callable

private val LOG = logger<ExportContextAction>()

/** The context as Markdown on the clipboard, with its full content rather than the picker's preview. */
internal class CopyAsMarkdownAction : ExportContextAction() {
    override val id = "copy.markdown"
    override val title get() = InsightBundle.message("context.action.copy")
    override val order = 10

    override fun isAvailable(request: ContextRequest) = true

    override fun perform(request: ContextRequest) =
        export(request, withSummaries = false) { export ->
            copyText(export.toMarkdown())
            report(request.project, InsightBundle.message("context.action.copy.done", export.context.label))
        }
}

/** The context as Markdown after the summaries the picker found for it, such as a file's summary before the file. */
internal class CopyWithSummariesAction : ExportContextAction() {
    override val id = "copy.markdownWithSummaries"
    override val title get() = InsightBundle.message("context.action.copy.summaries")
    override val order = 20

    override fun isAvailable(request: ContextRequest) = relatedSummaries(request.context, request.candidates).isNotEmpty()

    override fun perform(request: ContextRequest) =
        export(request, withSummaries = true) { export ->
            copyText(export.toMarkdown())
            report(request.project, InsightBundle.message("context.action.copy.done", export.context.label))
        }
}

/** The places the context covers as `path:lines`, one per line, for an agent that reads the files itself. */
internal class CopyReferencesAction : ExportContextAction() {
    override val id = "copy.references"
    override val title get() = InsightBundle.message("context.action.copy.references")
    override val order = 30

    override fun isAvailable(request: ContextRequest) = hasReferences(request.context)

    override fun perform(request: ContextRequest) {
        val linked = request.data[ContextKeys.LINKED_FILES].orEmpty()
        val context = request.context
        val copy = { export: ContextExport ->
            copyText(export.toReferences(linked))
            val done = InsightBundle.message("context.action.copy.done", context.label)
            report(request.project, if (export.notes.isEmpty()) done else "$done. ${export.notes.joinToString(" ")}")
        }
        // A directory without listed files needs its paths listed, without reading them; every other scope names its places.
        if (context.kind == ContextScopeKind.DIRECTORY && context.files.isEmpty()) {
            readInBackground(request, { it.directoryReferences() }, copy)
        } else if (context.files.size > MAX_EXPORT_FILES) {
            // A selection past the limit lists one file too many, so the cut is known; copy the same files other exports read.
            val listed = context.copy(files = context.files.take(MAX_EXPORT_FILES))
            copy(ContextExport(listed, listOf(listed), notes = listOf(onlyFirstFilesNote())))
        } else {
            copy(ContextExport(context, listOf(context)))
        }
    }
}

/** The same Markdown as [CopyAsMarkdownAction], saved to a file the user picks. */
internal class SaveAsMarkdownAction : ExportContextAction() {
    override val id = "copy.saveMarkdown"
    override val title get() = InsightBundle.message("context.action.save")
    override val order = 40

    override fun isAvailable(request: ContextRequest) = true

    override fun perform(request: ContextRequest) {
        val target =
            chooseExportFile(
                request.project,
                InsightBundle.message("context.action.save.title"),
                InsightBundle.message("context.action.save.description"),
                "md",
                suggestedContextFileName(request.context),
            ) ?: return
        export(request, withSummaries = false) { export ->
            writeExportFile(
                request.project,
                LOG,
                InsightBundle.message("context.action.save.title"),
                target,
                export.toMarkdown(),
                InsightBundle.message("context.action.save.done", export.context.label, target.fileName),
            )
        }
    }
}

/** A Copy action that exports the picked context's full content. */
internal abstract class ExportContextAction : ContextAction {
    override val group = "Copy"

    /**
     * Calls [done] on the EDT with the export of [request]. A context whose text is already complete is exported at once;
     * one that needs files read is read in a background read action, and [done] is skipped if the project closes first.
     */
    protected fun export(
        request: ContextRequest,
        withSummaries: Boolean,
        done: (ContextExport) -> Unit,
    ) {
        val summaries = if (withSummaries) relatedSummaries(request.context, request.candidates) else emptyList()
        if (!needsReading(request.context)) {
            done(ContextExport(request.context, listOf(request.context), summaries))
            return
        }
        readInBackground(request, { it.read().copy(summaries = summaries) }, done)
    }

    /** Calls [done] on the EDT with what [read] makes of [request] in a background read action, unless the project closes first. */
    protected fun readInBackground(
        request: ContextRequest,
        read: (ExportReader) -> ContextExport,
        done: (ContextExport) -> Unit,
    ) {
        report(request.project, InsightBundle.message("context.action.copy.reading", request.context.label))
        ReadAction
            .nonBlocking(Callable { read(ExportReader(request)) })
            .expireWith(projectDisposable(request.project))
            .finishOnUiThread(ModalityState.defaultModalityState(), done)
            .submit(AppExecutorUtil.getAppExecutorService())
    }
}

/** Whether exporting [context] reads content beyond its text: every file of a multi-file scope, or text the picker cut. */
internal fun needsReading(context: CodeContext) =
    context.kind == ContextScopeKind.DIRECTORY ||
        (context.kind == ContextScopeKind.CHANGE && context.files.isNotEmpty()) ||
        (context.kind != ContextScopeKind.SUMMARY && isCappedText(context.text))

/** The note of an export that left out files past [MAX_EXPORT_FILES]. */
private fun onlyFirstFilesNote() = "Only the first $MAX_EXPORT_FILES files are included."

/** Scope kinds that cover several files or none: a captured single-file source never belongs to them. */
private val MULTI_OR_SUMMARY_KINDS = setOf(ContextScopeKind.DIRECTORY, ContextScopeKind.CHANGE, ContextScopeKind.SUMMARY)

/** The largest file an export reads from disk. */
private const val MAX_EXPORT_FILE_BYTES = 2L * 1024 * 1024

/**
 * Reads the full content of a request's context under a read action: the review's captured diffs and sides where the host
 * passed them, else the project's documents and files.
 */
internal class ExportReader(
    private val request: ContextRequest,
) {
    private val context = request.context
    private val notes = mutableListOf<String>()
    private val reviewFiles: Map<String, ReviewFile> =
        (
            request.data[REVIEW_CONTEXT_FILES].orEmpty() +
                request.data[ContextKeys.REVIEW_SNAPSHOT]?.files.orEmpty() +
                listOfNotNull(request.data[ContextKeys.REVIEW_FILE])
        ).associateBy { it.path }
    private val linked = request.data[ContextKeys.LINKED_FILES].orEmpty().associateBy { it.path }
    private val sandbox = ProjectSandbox(request.project)

    fun read(): ContextExport {
        val parts =
            when (context.kind) {
                ContextScopeKind.DIRECTORY, ContextScopeKind.CHANGE -> fileParts()
                else -> listOf(fullSingle())
            }
        return ContextExport(context, parts.ifEmpty { listOf(context) }, notes = notes.toList())
    }

    /**
     * The paths of a directory scope, one empty part each, without reading the files: the list [toReferences] copies. A
     * listing past [MAX_EXPORT_FILES] files is cut with a note.
     */
    fun directoryReferences(): ContextExport {
        val paths = listedPaths()
        val parts =
            paths.take(MAX_EXPORT_FILES).map { path ->
                CodeContext(ContextScopeKind.FILE, "File ${path.substringAfterLast('/')}", path, null, null, context.side, "")
            }
        return ContextExport(context, parts.ifEmpty { listOf(context) }, notes = notes.toList())
    }

    /** The context itself, with its text read again in full when the picker cut it. */
    private fun fullSingle(): CodeContext {
        if (!isCappedText(context.text)) return context
        val full = fullText()
        if (full == null) notes += "Could not read the full text of ${context.location()}; it is cut as in the picker."
        return if (full == null) context else context.copy(text = full)
    }

    /**
     * The uncut text of a single scope: a report excerpt's selected text; a file diff or hunk from the review's patch; else the
     * scope's lines of the source captured with the pick, the review's side, or the current document or file.
     */
    private fun fullText(): String? {
        val path =
            context.path
                ?: return request.data[ContextKeys.REPORT_SELECTION_TEXT]?.takeIf { context.kind == ContextScopeKind.SELECTION }
        val review = reviewFiles[path]
        return when {
            context.kind == ContextScopeKind.FILE_DIFF -> review?.patch
            context.kind == ContextScopeKind.HUNK && context.isPatch -> {
                val lines = context.lines ?: return null
                review?.patch?.let { patch -> patchHunks(patch).firstOrNull { it.lines(context.side) == lines }?.text }
            }
            context.isPatch -> null
            else -> {
                val source = capturedSource(path, review) ?: sideText(path, review) ?: return null
                if (context.kind == ContextScopeKind.FILE) source else context.lines?.let { sliceLines(source, it) }
            }
        }
    }

    /**
     * The source text the host captured when it built the picker, as its scopes show it, even when the file has changed since.
     * Only for a scope of the one file the captured text belongs to; a review's captured sides take precedence.
     */
    private fun capturedSource(
        path: String,
        review: ReviewFile?,
    ): String? {
        if (review != null) return null
        val text = request.data[SUMMARY_SOURCE_TEXT] ?: return null
        val sourcePaths =
            request.candidates
                .filter { it.kind !in MULTI_OR_SUMMARY_KINDS }
                .mapNotNullTo(HashSet()) { it.path }
        return if (sourcePaths == setOf(path)) StringUtil.convertLineSeparators(text) else null
    }

    /** One part per file of a multi-file scope, up to [MAX_EXPORT_FILES] files. */
    private fun fileParts(): List<CodeContext> {
        val paths = listedPaths()
        var chars = 0
        val parts = mutableListOf<CodeContext>()
        for (path in paths.take(MAX_EXPORT_FILES)) {
            ProgressManager.checkCanceled()
            if (chars > MAX_EXPORT_CHARS) {
                notes += "The remaining files are left out: the export is limited to $MAX_EXPORT_CHARS characters."
                break
            }
            val part = filePart(path)
            if (part == null) {
                notes += "Could not read $path."
                continue
            }
            chars += part.text.length
            parts += part
        }
        return parts
    }

    /** The files a multi-file scope lists, else those under its directory; notes when there are more than [MAX_EXPORT_FILES]. */
    private fun listedPaths(): List<String> {
        val paths = context.files.ifEmpty { if (context.kind == ContextScopeKind.DIRECTORY) directoryFiles() else emptyList() }
        if (paths.size > MAX_EXPORT_FILES) notes += onlyFirstFilesNote()
        return paths
    }

    /** [path]'s diff when the scope is a patch, else its text on the scope's side, else its diff when that side has none. */
    private fun filePart(path: String): CodeContext? {
        val review = reviewFiles[path]
        val name = path.substringAfterLast('/')
        val absolutePath = review?.absolutePath ?: linked[path]?.absolutePath

        fun diff(patch: String) =
            CodeContext(ContextScopeKind.FILE_DIFF, "Diff of $name", path, absolutePath, null, SourceSide.CURRENT, patch, true)
        if (context.isPatch && review != null) return diff(review.patch)
        val text = sideText(path, review)
        if (text != null) return CodeContext(ContextScopeKind.FILE, "File $name", path, absolutePath, null, context.side, text)
        return review?.patch?.takeIf { it.isNotEmpty() }?.let(::diff)
    }

    /** [path]'s text on the context's side: the review's captured side, else the open document or the file on disk. */
    private fun sideText(
        path: String,
        review: ReviewFile?,
    ): String? {
        if (review != null) {
            val captured = if (context.side == SourceSide.BEFORE) review.before else review.after
            if (captured != null || context.side == SourceSide.BEFORE) return captured
        } else {
            // A code review's captured text, as the picker previewed it, even when the file has changed or gone since.
            request.data[CAPTURED_SOURCES]?.invoke(path)?.let { return StringUtil.convertLineSeparators(it) }
        }
        val file =
            request.data[ContextKeys.VIRTUAL_FILE]?.takeIf { it.isValid && !it.isDirectory && path == context.path }
                ?: findSourceFile(request.project, path, review?.absolutePath ?: linked[path]?.absolutePath ?: childPath(path))
                ?: return null
        return readText(file)
    }

    /** The absolute path of [path] inside the context's directory, when the context names one. */
    private fun childPath(path: String): String? {
        val directory = context.absolutePath ?: return null
        if (context.kind != ContextScopeKind.DIRECTORY) return null
        val prefix = context.path.orEmpty().let { if (it.isEmpty()) "" else "$it/" }
        return if (path.startsWith(prefix)) "$directory/${path.removePrefix(prefix)}" else null
    }

    /** The project-relative paths of the text files under the context's directory, skipping ignored and excluded ones. */
    private fun directoryFiles(): List<String> {
        val directory =
            request.data[ContextKeys.VIRTUAL_FILE]?.takeIf { it.isValid && it.isDirectory }
                ?: context.absolutePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }?.takeIf { it.isDirectory }
                ?: context.path?.let { path -> codeScopeRoots(request.project).firstNotNullOfOrNull { it.findFileByRelativePath(path) } }
                ?: return emptyList()
        val withheld = sandbox.locationDenials()
        if (withheld(directory) != null) return emptyList()
        val index = ProjectFileIndex.getInstance(request.project)
        val types = FileTypeRegistry.getInstance()
        val prefix = context.path.orEmpty().let { if (it.isEmpty()) "" else "$it/" }
        val found = mutableListOf<String>()
        VfsUtilCore.visitChildrenRecursively(
            directory,
            object : VirtualFileVisitor<Unit>() {
                override fun visitFile(file: VirtualFile): Boolean {
                    ProgressManager.checkCanceled()
                    if (found.size > MAX_EXPORT_FILES) return false
                    if (withheld(file) != null) return false
                    if (file != directory && (types.isFileIgnored(file) || index.isExcluded(file) || ProjectDataPaths.isInternal(file))) {
                        return false
                    }
                    if (!file.isDirectory && !file.fileType.isBinary) {
                        found += prefix + VfsUtilCore.getRelativePath(file, directory, '/')
                    }
                    return found.size <= MAX_EXPORT_FILES
                }
            },
        )
        return found.sorted()
    }

    /** [file]'s text with `\n` line breaks, its unsaved edits included; null for binary, very large or sandbox-withheld files. */
    private fun readText(file: VirtualFile): String? {
        if (sandbox.locationDenial(file) != null) return null
        if (file.fileType.isBinary || file.length > MAX_EXPORT_FILE_BYTES) return null
        val text =
            FileDocumentManager.getInstance().getCachedDocument(file)?.text
                ?: try {
                    VfsUtilCore.loadText(file)
                } catch (_: IOException) {
                    return null
                }
        return StringUtil.convertLineSeparators(text)
    }
}
