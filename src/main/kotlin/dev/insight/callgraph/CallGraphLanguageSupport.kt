package dev.insight.callgraph

import com.intellij.lang.Language
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.ResolveResult
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.graph.SymbolTrait

/**
 * Language-specific knowledge for the call graph. Implementations are registered from optional
 * plugin descriptors, so the plugin still loads in IDEs without a given language.
 * All methods are called inside a read action on a background thread.
 */
interface CallGraphLanguageSupport {
    /** True for declarations that are shown as call graph nodes (methods, functions, constructors…). */
    fun isFunction(element: PsiElement): Boolean

    /** The function called by [element], or null when [element] is not a call site. */
    fun resolveCall(element: PsiElement): PsiElement?

    /** A syntactic call or callable reference, including occurrences with no resolvable destination. */
    fun callSite(element: PsiElement): CallResolution? = resolveCall(element)?.let { CallResolution(element, listOf(it)) }

    /** Maps synthetic elements (for example Kotlin light methods seen from Java) to their source declaration. */
    fun unwrap(element: PsiElement): PsiElement? = null

    /** Follows an import binding or alias returned by reference resolution to the imported declaration. */
    fun unwrapImport(element: PsiElement): PsiElement? = null

    /** Complete source to read when opening a declaration whose PSI holds only its name (for example a binding). */
    fun explorationSource(element: PsiElement): PsiElement? = null

    /** References with the same inference context as IDE navigation; null uses the platform references. */
    fun navigationReferences(element: PsiElement): List<PsiReference>? = null

    /** True when [result] is a guess by name, for example a member access on a receiver of unknown type. */
    fun isNameMatch(result: ResolveResult): Boolean = false

    /**
     * Whether [result] is a confirmed target; false for a candidate the language reports as not applicable (for example a
     * Java overload the arguments do not fit), which must not become a call edge. Null, the default, has no opinion and defers to
     * [ResolveResult.isValidResult].
     */
    fun isConfirmed(result: ResolveResult): Boolean? = null

    fun supportsFile(file: PsiFile): Boolean = false

    /**
     * True for the PSI languages of the files this support covers (dialects included), so the application graph is
     * rebuilt only when code in them changes and other file types can be skipped before PSI lookup. The default accepts
     * every language.
     */
    fun supportsLanguage(language: Language): Boolean = true

    fun symbolKind(element: PsiElement): SymbolKind? = if (isFunction(element)) SymbolKind.FUNCTION else null

    /** Syntactic [SymbolTrait]s of [element], such as an interface or a test function; no reference resolution. */
    fun symbolTraits(element: PsiElement): Set<SymbolTrait> = emptySet()

    /** Explicit constant declarations, without reference resolution. */
    fun isConstant(element: PsiElement): Boolean = false

    fun relationKind(element: PsiElement): RelationKind? = null

    /** Declaration-only constructs that gap summaries must read whole, regardless of the ordinary gap budget. */
    fun keepGapWhole(element: PsiElement): Boolean = false

    /** Overridden declarations, resolved with the language's type substitution rules. */
    fun superMethods(element: PsiElement): List<PsiElement> = emptyList()

    companion object {
        val EP_NAME = ExtensionPointName.create<CallGraphLanguageSupport>("dev.insight.callGraphLanguageSupport")
    }
}

/** Optional PSI metadata for an existing call graph language adapter. */
interface CallGraphPsiSupport : CallGraphLanguageSupport {
    /** Null opts into the generic fallback. Use [ControlNode.OTHER] for an unrelated element. */
    fun controlNode(element: PsiElement): ControlNode? = null

    /** Public API visibility of a declaration, before accounting for its enclosing scopes. */
    fun isVisible(element: PsiElement): Boolean? = null

    fun overrides(element: PsiElement): Boolean = superMethods(element).isNotEmpty()

    fun docComment(element: PsiElement): PsiElement? = leadingDocComment(element)

    /** Package name as declared in this file. */
    fun packageName(file: PsiFile): String = ""

    /** Additional body delimiters for token-based declaration signatures. */
    fun isBodyDelimiter(token: PsiElement): Boolean = false
}

internal fun explorationSource(element: PsiElement): PsiElement =
    CallGraphLanguageSupport.EP_NAME.extensionList.firstNotNullOfOrNull { it.explorationSource(element) } ?: element

internal fun PsiElement.navigationReferences(
    supports: List<CallGraphLanguageSupport> = CallGraphLanguageSupport.EP_NAME.extensionList,
): List<PsiReference> = supports.firstNotNullOfOrNull { it.navigationReferences(this) } ?: references.toList()

/** PSI roles used to group calls and branch-ending exits. */
enum class ControlNode {
    IF,
    IF_PART,
    ELSE_PART,
    CONDITIONAL,
    SWITCH,
    CASE,
    LABEL,
    TRY,
    HANDLER,
    LOOP,
    BLOCK,
    LAMBDA,
    RETURN,
    THROW,
    RAISE,
    OTHER,
}

internal fun PsiFile.callGraphSupports(): List<CallGraphLanguageSupport> =
    CallGraphLanguageSupport.EP_NAME.extensionList.filter { it.supportsFile(this) }

internal fun leadingDocComment(element: PsiElement): PsiComment? {
    val first = generateSequence(element.firstChild) { it.nextSibling }.firstOrNull { it !is PsiWhiteSpace }
    if (first is PsiComment && first.text.startsWith("/**")) return first
    return commentAbove(element)?.takeIf { it.text.startsWith("/**") }
}

internal fun commentAbove(element: PsiElement): PsiComment? {
    val previous = element.prevSibling
    return if (previous is PsiWhiteSpace && previous.text.count { it == '\n' } <= 1) {
        previous.prevSibling as? PsiComment
    } else {
        previous as? PsiComment
    }
}
