package dev.insight.review.errors

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.psi.PsiFile

/**
 * Language-specific PSI extractor for error-handling constructs.
 * Implementations are registered in optional per-language plugin descriptors so the plugin loads in any IDE.
 * All methods are invoked inside a read action on a background thread.
 */
interface ErrorHandlingLanguageSupport {
    /** Returns true when this extractor handles [file]'s PSI tree. */
    fun supportsFile(file: PsiFile): Boolean

    /** Returns deterministic 1-based line ranges of error-handling constructs in [file]. */
    fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange>

    companion object {
        val EP_NAME = ExtensionPointName.create<ErrorHandlingLanguageSupport>("dev.insight.errorHandlingLanguageSupport")
    }
}
