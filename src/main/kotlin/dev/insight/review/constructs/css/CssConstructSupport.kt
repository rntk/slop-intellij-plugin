package dev.insight.review.constructs.css

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.css.CssAtRule
import com.intellij.psi.css.CssBlock
import com.intellij.psi.css.CssCustomPropertyAtRule
import com.intellij.psi.css.CssDeclaration
import com.intellij.psi.css.CssFunction
import com.intellij.psi.css.CssIdSelector
import com.intellij.psi.css.CssKeyframesRule
import com.intellij.psi.css.CssSelector
import com.intellij.psi.css.StylesheetFile
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructLanguageSupport
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.LineMapper
import dev.insight.review.constructs.constructRange

/**
 * Loaded only when the CSS plugin is present (see META-INF/dev.insight.workbench-call-graph-css.xml). Covers CSS and
 * the dialects built on its PSI (SCSS, Less) at the level of plain CSS.
 *
 * Stylesheets have no exceptions or statements, so most constructs are in the Styling category. Conditional at-rules
 * are conditions, and graceful degradation (a `var()` default, or a property repeated in one block so browsers keep
 * the last value they understand) counts as a fallback.
 */
class CssConstructSupport : ConstructLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is StylesheetFile

    override fun findConstructs(file: PsiFile): List<ConstructRange> {
        if (file !is StylesheetFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ConstructRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is CssDeclaration -> declaration(element, lines, found)
                        is CssBlock -> repeatedProperties(element, lines, found)
                        is CssFunction ->
                            if (element.name.equals("var", ignoreCase = true) && hasFallback(element)) {
                                found += constructRange(element, lines, ConstructKind.FALLBACK, "var() fallback")
                            }
                        is CssIdSelector -> {
                            val selector = PsiTreeUtil.getParentOfType(element, CssSelector::class.java) ?: element
                            found += constructRange(selector, lines, ConstructKind.ID_SELECTOR, element.text)
                        }
                        is CssKeyframesRule -> {
                            val keyword = atKeyword(element)
                            found += constructRange(element, lines, ConstructKind.ANIMATION, "@keyframes", header(element))
                            vendorPrefix(keyword)?.let {
                                found += constructRange(element, lines, ConstructKind.VENDOR_PREFIX, it, header(element))
                            }
                        }
                        is CssCustomPropertyAtRule ->
                            found += constructRange(element, lines, ConstructKind.CUSTOM_PROPERTY, "@property")
                        is CssAtRule -> {
                            val keyword = atKeyword(element)
                            if (keyword in CONDITIONAL_AT_RULES) {
                                found += constructRange(element, lines, ConstructKind.CONDITION, "@$keyword")
                            }
                        }
                    }
                    super.visitElement(element)
                }
            },
        )
        return found
    }

    private fun declaration(
        declaration: CssDeclaration,
        lines: LineMapper,
        out: MutableList<ConstructRange>,
    ) {
        val name = declaration.propertyName.lowercase()
        if (declaration.isCustomProperty) {
            out += constructRange(declaration, lines, ConstructKind.CUSTOM_PROPERTY, declaration.propertyName)
            return
        }
        if (declaration.isImportant) out += constructRange(declaration, lines, ConstructKind.IMPORTANT, "!important")
        val prefix = vendorPrefix(name)
        prefix?.let { out += constructRange(declaration, lines, ConstructKind.VENDOR_PREFIX, it) }
        val unprefixed = name.removePrefix(prefix.orEmpty())
        when {
            unprefixed == "z-index" -> out += constructRange(declaration, lines, ConstructKind.STACKING, "z-index")
            unprefixed.startsWith("animation") || unprefixed.startsWith("transition") ->
                out += constructRange(declaration, lines, ConstructKind.ANIMATION, unprefixed)
        }
    }

    /** `display: block; display: grid;` keeps the first value for browsers that reject the second. */
    private fun repeatedProperties(
        block: CssBlock,
        lines: LineMapper,
        out: MutableList<ConstructRange>,
    ) {
        block.declarations
            .filter { !it.isCustomProperty }
            .groupBy { it.propertyName.lowercase() }
            .filterValues { it.size > 1 }
            .forEach { (name, declarations) ->
                val range = TextRange(declarations.first().textRange.startOffset, declarations.last().textRange.endOffset)
                out += constructRange(declarations.first(), lines, ConstructKind.FALLBACK, "repeated $name", range)
            }
    }

    /** A comma at the top level of `var(--name, default)`; commas inside nested functions belong to them. */
    private fun hasFallback(function: CssFunction): Boolean {
        val text = function.text
        val open = text.indexOf('(').takeIf { it >= 0 } ?: return false
        var depth = 0
        for (i in open + 1 until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> if (depth == 0) return false else depth--
                ',' -> if (depth == 0) return true
            }
        }
        return false
    }

    /** The at-rule keyword without `@`, such as `media` or `-webkit-keyframes`. */
    private fun atKeyword(rule: PsiElement): String =
        rule.text
            .removePrefix("@")
            .takeWhile { it.isLetterOrDigit() || it == '-' || it == '_' }
            .lowercase()

    /** From the at-rule keyword up to its block, so a long rule is shown by its header line. */
    private fun header(rule: PsiElement): TextRange {
        val brace = rule.text.indexOf('{')
        val start = rule.textRange.startOffset
        return if (brace > 0) {
            TextRange(
                start,
                start +
                    rule.text
                        .substring(0, brace)
                        .trimEnd()
                        .length,
            )
        } else {
            rule.textRange
        }
    }

    private fun vendorPrefix(name: String): String? = VENDOR_PREFIXES.firstOrNull { name.startsWith(it) && name.length > it.length }

    private companion object {
        val CONDITIONAL_AT_RULES = setOf("media", "container", "supports", "document", "-moz-document")
        val VENDOR_PREFIXES = listOf("-webkit-", "-moz-", "-ms-", "-o-")
    }
}
