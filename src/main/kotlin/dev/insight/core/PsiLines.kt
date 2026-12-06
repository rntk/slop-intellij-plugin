package dev.insight.core

import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager

/**
 * Line arithmetic for PSI offsets. Lines match the text the PSI was built from, never uncommitted editor text, so they agree
 * with PSI offsets even while typing is not yet committed. Lines are 0-based; line ends exclude the separator. Call under a
 * read action.
 */
internal object PsiLines {
    /**
     * The document text [file]'s PSI was built from: the document itself when committed, otherwise its last committed
     * snapshot. Files without a document get a detached copy of the PSI text, cached until the PSI changes.
     */
    fun document(file: PsiFile): Document {
        val manager = PsiDocumentManager.getInstance(file.project)
        manager.getLastCommittedDocument(file)?.let { return it }
        return CachedValuesManager.getCachedValue(file) {
            CachedValueProvider.Result.create(
                EditorFactory.getInstance().createDocument(file.viewProvider.contents).apply { setReadOnly(true) },
                file,
            )
        }
    }

    /** The 0-based line containing [offset], clamped into the text. */
    fun lineOf(
        file: PsiFile,
        offset: Int,
    ): Int = document(file).let { it.getLineNumber(offset.coerceIn(0, it.textLength)) }

    fun lineStart(
        file: PsiFile,
        line: Int,
    ): Int = document(file).getLineStartOffset(line)

    fun lineEnd(
        file: PsiFile,
        line: Int,
    ): Int = document(file).getLineEndOffset(line)
}
