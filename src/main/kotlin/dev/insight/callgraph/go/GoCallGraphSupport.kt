package dev.insight.callgraph.go

import com.goide.GoLanguage
import com.goide.psi.GoAnonymousFieldDefinition
import com.goide.psi.GoBlock
import com.goide.psi.GoCallExpr
import com.goide.psi.GoCaseClause
import com.goide.psi.GoCommClause
import com.goide.psi.GoConstDefinition
import com.goide.psi.GoConstSpec
import com.goide.psi.GoElseStatement
import com.goide.psi.GoFieldDeclaration
import com.goide.psi.GoFieldDefinition
import com.goide.psi.GoFile
import com.goide.psi.GoForStatement
import com.goide.psi.GoFunctionDeclaration
import com.goide.psi.GoFunctionLit
import com.goide.psi.GoFunctionOrMethodDeclaration
import com.goide.psi.GoGoStatement
import com.goide.psi.GoIfStatement
import com.goide.psi.GoImportDeclaration
import com.goide.psi.GoImportSpec
import com.goide.psi.GoInterfaceType
import com.goide.psi.GoMethodSpec
import com.goide.psi.GoParamDefinition
import com.goide.psi.GoParameterDeclaration
import com.goide.psi.GoReceiver
import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoReturnStatement
import com.goide.psi.GoSelectStatement
import com.goide.psi.GoStructType
import com.goide.psi.GoSwitchStatement
import com.goide.psi.GoTypeDeclaration
import com.goide.psi.GoTypeParamDefinition
import com.goide.psi.GoTypeSpec
import com.goide.psi.GoVarDefinition
import com.goide.psi.GoVarSpec
import com.intellij.lang.Language
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import dev.insight.callgraph.CallGraphPsiSupport
import dev.insight.callgraph.CallResolution
import dev.insight.callgraph.ControlNode
import dev.insight.callgraph.ControlNode.BLOCK
import dev.insight.callgraph.ControlNode.CASE
import dev.insight.callgraph.ControlNode.IF
import dev.insight.callgraph.ControlNode.LAMBDA
import dev.insight.callgraph.ControlNode.LOOP
import dev.insight.callgraph.ControlNode.OTHER
import dev.insight.callgraph.ControlNode.RETURN
import dev.insight.callgraph.ControlNode.SWITCH
import dev.insight.callgraph.commentAbove
import dev.insight.callgraph.resolveTargets
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.graph.SymbolTrait

/**
 * Loaded only when the Go plugin is present (see META-INF/dev.insight.workbench-call-graph-go.xml).
 * Function literals are not functions: their calls belong to the enclosing declaration.
 */
class GoCallGraphSupport : CallGraphPsiSupport {
    override fun supportsFile(file: PsiFile) = file is GoFile

    override fun supportsLanguage(language: Language) = language.isKindOf(GoLanguage.INSTANCE)

    override fun controlNode(element: PsiElement): ControlNode =
        when (element) {
            is GoIfStatement -> IF
            is GoSwitchStatement, is GoSelectStatement -> SWITCH
            is GoCaseClause, is GoCommClause -> CASE
            is GoForStatement -> LOOP
            is GoBlock, is GoElseStatement -> BLOCK
            is GoFunctionLit -> LAMBDA
            is GoReturnStatement -> RETURN
            else -> OTHER
        }

    override fun isVisible(element: PsiElement): Boolean? = (element as? PsiNamedElement)?.name?.firstOrNull()?.isUpperCase()

    override fun docComment(element: PsiElement): PsiElement? =
        commentAbove(element)?.takeIf { it.text.startsWith("//") } ?: super.docComment(element)

    override fun packageName(file: PsiFile): String = (file as? GoFile)?.packageName.orEmpty()

    override fun explorationSource(element: PsiElement): PsiElement? =
        when (element) {
            is GoVarDefinition -> element.parent as? GoVarSpec
            is GoConstDefinition -> element.parent as? GoConstSpec
            is GoFieldDefinition -> element.parent as? GoFieldDeclaration
            is GoParamDefinition -> element.parent as? GoParameterDeclaration
            else -> null
        }

    override fun keepGapWhole(element: PsiElement): Boolean =
        when (element) {
            is GoTypeSpec -> true
            // Include the `type` keyword, but never widen to an entire grouped declaration.
            is GoTypeDeclaration -> element.lparen == null && element.typeSpecList.singleOrNull()?.let(::keepGapWhole) == true
            else -> false
        }

    override fun isConstant(element: PsiElement): Boolean = element is GoConstDefinition

    override fun symbolKind(element: PsiElement): SymbolKind? =
        when (element) {
            is GoTypeSpec -> SymbolKind.CLASS
            is GoFieldDefinition -> SymbolKind.PROPERTY
            is GoVarDefinition, is GoConstDefinition -> SymbolKind.VARIABLE
            is GoParamDefinition, is GoReceiver, is GoTypeParamDefinition -> SymbolKind.PARAMETER
            else -> if (isFunction(element)) SymbolKind.FUNCTION else null
        }

    override fun symbolTraits(element: PsiElement): Set<SymbolTrait> =
        when (element) {
            is GoTypeSpec ->
                when {
                    element.isTypeAlias -> setOf(SymbolTrait.TYPE_ALIAS)
                    element.specType.type is GoInterfaceType -> setOf(SymbolTrait.INTERFACE)
                    element.specType.type is GoStructType -> setOf(SymbolTrait.STRUCT)
                    else -> emptySet()
                }
            is GoFunctionDeclaration -> {
                val name = element.name.orEmpty()
                setOfNotNull(
                    // Go has no constructors; NewX functions are the convention.
                    SymbolTrait.CONSTRUCTOR.takeIf { name.length > 3 && name.startsWith("New") && name[3].isUpperCase() },
                    SymbolTrait.TEST.takeIf {
                        element.containingFile.name.endsWith("_test.go") && TEST_PREFIXES.any(name::startsWith)
                    },
                )
            }
            is GoFunctionLit -> setOf(SymbolTrait.LAMBDA)
            is GoGoStatement -> setOf(SymbolTrait.ASYNC)
            else -> emptySet()
        }

    override fun relationKind(element: PsiElement): RelationKind? =
        when {
            element is GoImportDeclaration || element is GoImportSpec -> RelationKind.IMPORT
            // Embedded struct fields and embedded interfaces (method specs without a name) promote the outer type's methods.
            element is GoAnonymousFieldDefinition -> RelationKind.INHERITS
            element is GoMethodSpec && element.identifier == null -> RelationKind.INHERITS
            else -> null
        }

    /** Interface method specs count as functions, like abstract Java methods, so interface calls stay visible. */
    override fun isFunction(element: PsiElement) =
        when (element) {
            is GoFunctionOrMethodDeclaration -> element.name != null
            is GoMethodSpec -> element.identifier != null
            else -> false
        }

    override fun resolveCall(element: PsiElement): PsiElement? {
        val callee = (element as? GoCallExpr)?.expression as? GoReferenceExpression ?: return null
        return callee.reference.resolve()?.takeIf(::isFunction)
    }

    override fun callSite(element: PsiElement): CallResolution? {
        val callee = (element as? GoCallExpr)?.expression ?: return null
        return CallResolution(callee, callee.references.flatMap(::resolveTargets).filter { isFunction(it) || it is GoTypeSpec })
    }
}

private val TEST_PREFIXES = listOf("Test", "Benchmark", "Fuzz", "Example")
