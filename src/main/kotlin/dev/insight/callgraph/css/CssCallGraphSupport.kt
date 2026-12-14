package dev.insight.callgraph.css

import com.intellij.lang.Language
import com.intellij.lang.css.CSSLanguage
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.css.CssCustomPropertyAtRule
import com.intellij.psi.css.CssDeclaration
import com.intellij.psi.css.CssImport
import com.intellij.psi.css.CssKeyframesRule
import com.intellij.psi.css.CssRuleset
import com.intellij.psi.css.StylesheetFile
import dev.insight.callgraph.CallGraphLanguageSupport
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind

/**
 * Loaded only when the CSS plugin is present (see META-INF/dev.insight.workbench-call-graph-css.xml).
 * Covers CSS and the dialects built on its PSI (SCSS, Less, PostCSS) at the level of plain CSS.
 *
 * CSS has no functions or calls, so stylesheets contribute declarations, imports and references only: rule sets and
 * `@keyframes` are symbols, custom properties (`--name: …` and `@property --name`) are properties, `@import` links
 * files, and `var(--name)`, `animation-name` and `url(…)` become references through the platform's CSS references.
 */
class CssCallGraphSupport : CallGraphLanguageSupport {
    override fun supportsFile(file: PsiFile) = file is StylesheetFile

    override fun supportsLanguage(language: Language) = language.isKindOf(CSSLanguage.INSTANCE)

    override fun isFunction(element: PsiElement) = false

    override fun resolveCall(element: PsiElement): PsiElement? = null

    override fun symbolKind(element: PsiElement): SymbolKind? =
        when (element) {
            is CssRuleset, is CssKeyframesRule -> SymbolKind.SYMBOL
            is CssCustomPropertyAtRule -> SymbolKind.PROPERTY
            is CssDeclaration -> if (element.isCustomProperty) SymbolKind.PROPERTY else null
            else -> null
        }

    override fun relationKind(element: PsiElement): RelationKind? = if (element is CssImport) RelationKind.IMPORT else null

    override fun unwrapImport(element: PsiElement): PsiElement? = (element as? CssImport)?.resolve()?.firstOrNull()

    override fun keepGapWhole(element: PsiElement) = element is CssCustomPropertyAtRule
}
