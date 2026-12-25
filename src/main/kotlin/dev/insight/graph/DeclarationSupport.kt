package dev.insight.graph

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile

/**
 * The part of a language's call graph support that says what a declaration is, for code below the call graph. The
 * implementations are the `dev.insight.callGraphLanguageSupport` extensions; see `CallGraphLanguageSupport`.
 * All methods are called inside a read action on a background thread.
 */
interface DeclarationSupport {
    /** Maps synthetic elements (for example Kotlin light methods seen from Java) to their source declaration. */
    fun unwrap(element: PsiElement): PsiElement? = null

    fun symbolKind(element: PsiElement): SymbolKind?

    companion object {
        private val EP_NAME = ExtensionPointName.create<DeclarationSupport>("dev.insight.callGraphLanguageSupport")

        /** Every registered support, by the call graph's extension point. */
        val all: List<DeclarationSupport>
            get() = EP_NAME.extensionList
    }
}

/** What kind of symbol [element] declares; null when it is not a declaration that any of [supports] knows. */
internal fun declarationKind(
    element: PsiElement,
    supports: List<DeclarationSupport> = DeclarationSupport.all,
): SymbolKind? = if (element is PsiFile) SymbolKind.FILE else supports.firstNotNullOfOrNull { it.symbolKind(element) }

/** The source declaration behind [element]: unwrapped from a synthetic element, or its navigation element. */
internal fun declarationSource(element: PsiElement): PsiElement =
    DeclarationSupport.all.firstNotNullOfOrNull { it.unwrap(element) } ?: element.navigationElement
