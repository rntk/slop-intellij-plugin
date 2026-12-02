package dev.insight.core

import com.intellij.psi.PsiElement

/**
 * At most the first [maxLength] characters of this element's text. Unlike `text.take(n)`, a large element such as a
 * whole class or file is not copied into a string first. Needs a read action.
 */
fun PsiElement.textPrefix(maxLength: Int): String {
    if (maxLength <= 0) return ""
    val range = textRange
    if (range == null || range.length <= maxLength) return text.orEmpty()
    val contents = containingFile?.viewProvider?.contents
    val start = range.startOffset
    if (contents != null && containingFile?.textLength == contents.length && range.endOffset <= contents.length) {
        return contents.subSequence(start, start + maxLength).toString()
    }
    return text.orEmpty().take(maxLength)
}
