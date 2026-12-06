package dev.insight.callgraph.javascript

import com.intellij.lang.Language
import com.intellij.lang.ecmascript6.psi.ES6ExportDeclaration
import com.intellij.lang.ecmascript6.psi.ES6ExportDefaultAssignment
import com.intellij.lang.ecmascript6.psi.ES6ImportDeclaration
import com.intellij.lang.ecmascript6.psi.ES6ImportExportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportedBinding
import com.intellij.lang.ecmascript6.psi.JSClassExpression
import com.intellij.lang.javascript.JavascriptLanguage
import com.intellij.lang.javascript.documentation.JSDocumentationUtils
import com.intellij.lang.javascript.psi.JSBlockStatement
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSCaseClause
import com.intellij.lang.javascript.psi.JSCatchBlock
import com.intellij.lang.javascript.psi.JSConditionalExpression
import com.intellij.lang.javascript.psi.JSField
import com.intellij.lang.javascript.psi.JSFile
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSFunctionExpression
import com.intellij.lang.javascript.psi.JSIfStatement
import com.intellij.lang.javascript.psi.JSLoopStatement
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSParameter
import com.intellij.lang.javascript.psi.JSParenthesizedExpression
import com.intellij.lang.javascript.psi.JSProperty
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSReturnStatement
import com.intellij.lang.javascript.psi.JSStaticBlock
import com.intellij.lang.javascript.psi.JSSwitchStatement
import com.intellij.lang.javascript.psi.JSThrowStatement
import com.intellij.lang.javascript.psi.JSTryStatement
import com.intellij.lang.javascript.psi.JSVarStatement
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.TypeScriptEnum
import com.intellij.lang.javascript.psi.ecma6.TypeScriptEnumField
import com.intellij.lang.javascript.psi.ecma6.TypeScriptImportStatement
import com.intellij.lang.javascript.psi.ecma6.TypeScriptInterface
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeAlias
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeParameter
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeList
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeListOwner
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.lang.javascript.psi.ecmal4.JSReferenceList
import com.intellij.lang.javascript.psi.resolve.JSResolveResult
import com.intellij.lang.javascript.psi.stubs.JSImplicitElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.ResolveResult
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.callgraph.CallGraphPsiSupport
import dev.insight.callgraph.CallResolution
import dev.insight.callgraph.ControlNode
import dev.insight.callgraph.ControlNode.BLOCK
import dev.insight.callgraph.ControlNode.CASE
import dev.insight.callgraph.ControlNode.CONDITIONAL
import dev.insight.callgraph.ControlNode.HANDLER
import dev.insight.callgraph.ControlNode.IF
import dev.insight.callgraph.ControlNode.LAMBDA
import dev.insight.callgraph.ControlNode.LOOP
import dev.insight.callgraph.ControlNode.OTHER
import dev.insight.callgraph.ControlNode.RETURN
import dev.insight.callgraph.ControlNode.SWITCH
import dev.insight.callgraph.ControlNode.THROW
import dev.insight.callgraph.ControlNode.TRY
import dev.insight.callgraph.resolveTargets
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.graph.SymbolTrait

/**
 * Loaded only when the JavaScript plugin is present (see META-INF/dev.insight.workbench-call-graph-javascript.xml).
 * One class covers JS, JSX, TS and TSX, which all share the [JSFile] PSI.
 *
 * Functions are declarations, methods, constructors, accessors and signatures, plus variables, fields and
 * object properties initialised with an arrow or function expression (`const f = () => …`). The binding is the
 * node; the function expression itself is not, so the two never count twice. Anonymous callbacks are not
 * functions: their calls belong to the enclosing function.
 */
class JavaScriptCallGraphSupport : CallGraphPsiSupport {
    override fun supportsFile(file: PsiFile) = file is JSFile

    override fun supportsLanguage(language: Language) = language.isKindOf(JavascriptLanguage)

    override fun controlNode(element: PsiElement): ControlNode =
        when (element) {
            is JSIfStatement -> IF
            is JSConditionalExpression -> CONDITIONAL
            is JSSwitchStatement -> SWITCH
            is JSCaseClause -> CASE
            is JSTryStatement -> TRY
            is JSCatchBlock -> HANDLER
            is JSLoopStatement -> LOOP
            is JSBlockStatement -> BLOCK
            is JSFunctionExpression -> LAMBDA
            is JSReturnStatement -> RETURN
            is JSThrowStatement -> THROW
            else -> OTHER
        }

    override fun isVisible(element: PsiElement): Boolean {
        val attributes = (element as? JSAttributeListOwner)?.attributeList
        if (attributes?.explicitAccessType == JSAttributeList.AccessType.PRIVATE) return false
        if (generateSequence(element.parent) { it.parent }.any { it is JSClass || it is TypeScriptInterface }) return true
        val declaration = (element.parent as? JSVarStatement) ?: element
        return (declaration as? JSAttributeListOwner)?.hasModifier(JSAttributeList.ModifierType.EXPORT) == true ||
            declaration.parent is ES6ExportDefaultAssignment
    }

    override fun overrides(element: PsiElement): Boolean =
        (element as? JSAttributeListOwner)?.hasModifier(JSAttributeList.ModifierType.OVERRIDE) == true

    override fun docComment(element: PsiElement): PsiElement? = JSDocumentationUtils.findOwnDocComment(element) ?: super.docComment(element)

    override fun explorationSource(element: PsiElement): PsiElement? =
        when {
            element is JSVariable && element !is JSParameter && element.initializer == null ->
                PsiTreeUtil.getParentOfType(element, JSVarStatement::class.java)
            else -> null
        }

    override fun keepGapWhole(element: PsiElement): Boolean =
        when (element) {
            is TypeScriptInterface, is TypeScriptEnum, is TypeScriptTypeAlias -> true
            is JSClass -> element !is JSClassExpression && element.name != null && isDeclarationOnly(element)
            is ES6ExportDefaultAssignment -> element.namedElement?.let(::keepGapWhole) == true
            else -> false
        }

    private fun isDeclarationOnly(element: JSClass): Boolean =
        element.functions.all { it.block == null } &&
            element.fields.none { field ->
                isBinding(field) ||
                    PsiTreeUtil.findChildOfAnyType(field.initializer, JSFunctionExpression::class.java, JSClassExpression::class.java) !=
                    null
            } &&
            element.members.none { it is JSStaticBlock || (it is JSClass && !keepGapWhole(it)) }

    /** The function expression held by a variable, field or property, looking through parentheses. */
    private fun functionValue(element: PsiElement): JSFunctionExpression? {
        var value =
            when (element) {
                is JSParameter -> null
                is JSVariable -> element.initializer
                is JSProperty -> if (element is JSFunction) null else element.value
                else -> null
            }
        while (value is JSParenthesizedExpression) value = value.innerExpression
        return value as? JSFunctionExpression
    }

    private fun isBinding(element: PsiElement) = functionValue(element) != null

    /**
     * `export default function App() {}` is parsed as a default export holding a named function expression; it declares
     * `App` as a declaration would.
     */
    private fun isDefaultExportedFunction(element: JSFunctionExpression) =
        element.parent is ES6ExportDefaultAssignment && !element.name.isNullOrEmpty()

    override fun isFunction(element: PsiElement) =
        when (element) {
            is JSFunctionExpression -> isDefaultExportedFunction(element)
            is JSFunction -> true
            else -> isBinding(element)
        }

    override fun isConstant(element: PsiElement): Boolean = element is TypeScriptEnumField || (element is JSVariable && element.isConst)

    override fun symbolKind(element: PsiElement): SymbolKind? =
        when {
            isFunction(element) -> SymbolKind.FUNCTION
            element is TypeScriptTypeParameter -> SymbolKind.PARAMETER
            element is JSParameter -> if (isParameterProperty(element)) SymbolKind.PROPERTY else SymbolKind.PARAMETER
            element is TypeScriptTypeAlias -> SymbolKind.SYMBOL
            element is TypeScriptEnum -> SymbolKind.CLASS
            element is TypeScriptEnumField -> SymbolKind.PROPERTY
            element is JSClass -> if (element.name != null) SymbolKind.CLASS else null
            element is JSField -> SymbolKind.PROPERTY
            element is JSVariable -> SymbolKind.VARIABLE
            element is JSProperty -> SymbolKind.PROPERTY
            else -> null
        }

    /** `constructor(private x: number)` also declares a field. */
    private fun isParameterProperty(parameter: JSParameter) =
        parameter.attributeList?.let {
            it.explicitAccessType != null || it.findModifierElement(JSAttributeList.ModifierType.READONLY) != null
        } == true

    override fun symbolTraits(element: PsiElement): Set<SymbolTrait> =
        when (element) {
            is TypeScriptInterface -> setOf(SymbolTrait.INTERFACE)
            is TypeScriptEnum -> setOf(SymbolTrait.ENUM)
            is TypeScriptTypeAlias -> setOf(SymbolTrait.TYPE_ALIAS)
            is JSFunction ->
                setOfNotNull(
                    SymbolTrait.CONSTRUCTOR.takeIf { element.isConstructor },
                    SymbolTrait.ASYNC.takeIf { element.isAsync },
                    SymbolTrait.LAMBDA.takeIf { element is JSFunctionExpression && !isDefaultExportedFunction(element) },
                )
            // Test runners declare tests as calls: it("…", …) and test("…", …), including .only and .each forms.
            is JSCallExpression -> {
                val callee = element.methodExpression as? JSReferenceExpression
                val root = generateSequence(callee) { it.qualifier as? JSReferenceExpression }.lastOrNull()
                if (root?.qualifier == null && root?.referenceName in TEST_CALLS && element.arguments.size >= 2) {
                    setOf(SymbolTrait.TEST)
                } else {
                    emptySet()
                }
            }
            else -> emptySet()
        }

    override fun relationKind(element: PsiElement): RelationKind? =
        when (element) {
            is ES6ImportDeclaration, is TypeScriptImportStatement -> RelationKind.IMPORT
            is ES6ExportDeclaration -> if (element.isReExport) RelationKind.IMPORT else null
            is JSCallExpression -> if (element !is JSNewExpression && element.isRequireCall) RelationKind.IMPORT else null
            is JSReferenceList -> RelationKind.INHERITS
            else -> null
        }

    override fun resolveCall(element: PsiElement): PsiElement? {
        if (element !is JSCallExpression) return null
        val callee = element.methodExpression as? JSReferenceExpression ?: return null
        val targets = callee.multiResolve(false).mapNotNull { it.element }
        return targets.firstNotNullOfOrNull { callTarget(it) }
    }

    override fun callSite(element: PsiElement): CallResolution? {
        val callee = (element as? JSCallExpression)?.methodExpression ?: return null

        fun targets(inferredOnly: Boolean) =
            callee.references
                .flatMap { resolveTargets(it, inferredOnly) }
                .flatMap(::declarations)
                .mapNotNull(::callTarget)
                .filter { isFunction(it) || it is JSClass }
                .distinct()
        // On a receiver of unknown type the IDE matches members by name; keep those only when nothing is inferred.
        val inferred = targets(inferredOnly = true)
        val targets = inferred.ifEmpty { targets(inferredOnly = false) }
        return CallResolution(
            callee,
            targets,
            (callee as? JSReferenceExpression)?.qualifier,
            byName = inferred.isEmpty() && targets.isNotEmpty(),
        )
    }

    private fun declarations(element: PsiElement): List<PsiElement> =
        when (element) {
            is ES6ImportedBinding -> element.findReferencedElements().toList()
            is ES6ImportExportSpecifier -> element.references.flatMap(::resolveTargets)
            else -> listOf(element)
        }.map { exported(it) ?: it }.filter { it !is ES6ImportedBinding && it !is ES6ImportExportSpecifier }

    /** Follows imports to the declaration, then maps classes to their constructor when they have one. */
    private fun callTarget(resolved: PsiElement): PsiElement? {
        val target = declaration(resolved) ?: return null
        val unwrapped = unwrap(target) ?: target
        return if (unwrapped is JSClass) unwrapped.constructor ?: unwrapped else unwrapped
    }

    /** Resolves import bindings (`import { f } from './a'`) to what they import. */
    private fun declaration(element: PsiElement): PsiElement? =
        when (element) {
            is ES6ImportedBinding -> element.findReferencedElements().firstOrNull()
            is ES6ImportExportSpecifier -> element.references.firstNotNullOfOrNull { it.resolve() }
            else -> element
        }?.let { exported(it) ?: it }?.takeIf { it !is ES6ImportedBinding && it !is ES6ImportExportSpecifier }

    /** The function or class named by `export default function App` or `export default class App`, which imports resolve to. */
    private fun exported(element: PsiElement): PsiElement? =
        (element as? ES6ExportDefaultAssignment)?.namedElement?.takeIf { isFunction(it) || it is JSClass }

    /** A partial result names a member found by name alone, as for `cfg.render()` when the type of `cfg` is unknown. */
    override fun isNameMatch(result: ResolveResult): Boolean = (result as? JSResolveResult)?.status?.isPartial == true

    /**
     * JS and TS resolution flags candidates with type or visibility problems as invalid, but types are inferred and the
     * name still identifies the intended callee, so every candidate stays a target.
     */
    override fun isConfirmed(result: ResolveResult): Boolean? = if (result is JSResolveResult) true else null

    override fun unwrapImport(element: PsiElement): PsiElement? = declaration(element)?.takeIf { it !== element }

    override fun unwrap(element: PsiElement): PsiElement? =
        when (element) {
            // Implicit elements are index-level stand-ins for the declaration that provides them.
            is JSImplicitElement -> element.parent?.takeIf { it !is PsiFile }
            is ES6ExportDefaultAssignment -> exported(element)
            // A function expression is represented by the variable, field or property that holds it.
            is JSFunctionExpression ->
                (element.parent as? JSVariable ?: element.parent as? JSProperty)
                    ?.takeIf { isBinding(it) }
            else -> null
        }
}

private val TEST_CALLS = setOf("it", "test")
