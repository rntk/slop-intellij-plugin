package dev.insight.review.constructs

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.psi.PsiFile

/**
 * Language-specific PSI extractor for syntax constructs.
 * Implementations are registered in optional per-language plugin descriptors so the plugin loads in any IDE.
 * All methods are invoked inside a read action on a background thread.
 */
interface ConstructLanguageSupport {
    /** Returns true when this extractor handles [file]'s PSI tree. */
    fun supportsFile(file: PsiFile): Boolean

    /** Returns deterministic 1-based line ranges of constructs in [file]. */
    fun findConstructs(file: PsiFile): List<ConstructRange>

    companion object {
        val EP_NAME = ExtensionPointName.create<ConstructLanguageSupport>("dev.insight.constructLanguageSupport")
    }
}
