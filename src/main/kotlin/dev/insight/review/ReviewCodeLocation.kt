package dev.insight.review

import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.agent.SourceSide
import dev.insight.agent.findSourceFile
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource

private class VerifiedText(
    val document: Document,
    val stamp: Long,
    val matches: Boolean,
)

/** Coordinates in captured source, never in a rendered patch or a unified diff document. */
internal data class ReviewCodeLocation(
    val path: String,
    val source: SourceFullText,
    val line: Int,
    val column: Int,
    val absolutePath: String? = null,
    val side: SourceSide = SourceSide.CURRENT,
    val reviewFile: ReviewFile? = null,
) {
    constructor(
        path: String,
        text: String,
        line: Int,
        column: Int,
        absolutePath: String? = null,
        side: SourceSide = SourceSide.CURRENT,
        reviewFile: ReviewFile? = null,
    ) : this(path, SourceFullText.of(text), line, column, absolutePath, side, reviewFile)

    /** The whole file's captured text, or null when it is no longer available. May read from disk, so keep it off the EDT. */
    val text: String? get() = source.read()

    private val normalizedText: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { text?.let(StringUtil::convertLineSeparators) }

    /** Whether this points into the version of [file] whose text [fileText] reads; the texts are read only when they must be compared. */
    fun isIn(
        file: ReviewSource,
        fileText: () -> String? = { file.text },
    ): Boolean = source.isOf(file) ?: fileText()?.let { StringUtil.convertLineSeparators(it) == normalizedText } ?: false

    @Volatile private var verified: VerifiedText? = null

    private fun matches(document: Document): Boolean {
        val stamp = document.modificationStamp
        verified?.takeIf { it.document === document && it.stamp == stamp }?.let { return it.matches }
        val text = normalizedText
        val matches = text != null && document.textLength == text.length && document.immutableCharSequence.contentEquals(text)
        verified = VerifiedText(document, stamp, matches)
        return matches
    }

    /**
     * Presentation check for action updates. Caller holds read access. It never loads a document: it only looks at a
     * document that is already cached, and compares its text once per modification stamp. A file that is not loaded only has
     * to exist. [resolve] makes the exact decision before anything is opened.
     */
    fun mayResolve(project: Project): Boolean {
        if (project.isDisposed || line < 1 || column < 0) return false
        val file = findSourceFile(project, path, absolutePath) ?: return false
        val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return true
        if (!matches(document)) return false
        val row = line - 1
        return row in 0 until document.lineCount && document.getLineStartOffset(row) + column < document.getLineEndOffset(row)
    }

    /** Exact check. Caller holds read access. Unsaved changes count as changes too. */
    fun resolve(project: Project): Pair<VirtualFile, Int>? {
        if (project.isDisposed || line < 1 || column < 0) return null
        val file = findSourceFile(project, path, absolutePath) ?: return null
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return null
        if (!matches(document)) return null
        val row = line - 1
        if (row !in 0 until document.lineCount) return null
        val offset = document.getLineStartOffset(row) + column
        if (offset >= document.getLineEndOffset(row)) return null
        return file to offset
    }
}
