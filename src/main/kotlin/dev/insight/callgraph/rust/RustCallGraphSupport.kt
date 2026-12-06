package dev.insight.callgraph.rust

import com.intellij.lang.Language
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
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
import kotlinx.coroutines.CancellationException
import org.rust.lang.RsLanguage
import org.rust.lang.core.psi.RsBlock
import org.rust.lang.core.psi.RsBlockExpr
import org.rust.lang.core.psi.RsCallExpr
import org.rust.lang.core.psi.RsConstParameter
import org.rust.lang.core.psi.RsConstant
import org.rust.lang.core.psi.RsElseBranch
import org.rust.lang.core.psi.RsEnumItem
import org.rust.lang.core.psi.RsEnumVariant
import org.rust.lang.core.psi.RsExprStmt
import org.rust.lang.core.psi.RsExternCrateItem
import org.rust.lang.core.psi.RsFile
import org.rust.lang.core.psi.RsForExpr
import org.rust.lang.core.psi.RsFunction
import org.rust.lang.core.psi.RsIfExpr
import org.rust.lang.core.psi.RsImplItem
import org.rust.lang.core.psi.RsLambdaExpr
import org.rust.lang.core.psi.RsLetDecl
import org.rust.lang.core.psi.RsLetExpr
import org.rust.lang.core.psi.RsLoopExpr
import org.rust.lang.core.psi.RsMatchArm
import org.rust.lang.core.psi.RsMatchExpr
import org.rust.lang.core.psi.RsMembers
import org.rust.lang.core.psi.RsMethodCallExpr
import org.rust.lang.core.psi.RsModDeclItem
import org.rust.lang.core.psi.RsModItem
import org.rust.lang.core.psi.RsNamedFieldDecl
import org.rust.lang.core.psi.RsPat
import org.rust.lang.core.psi.RsPatBinding
import org.rust.lang.core.psi.RsPatField
import org.rust.lang.core.psi.RsPatFieldFull
import org.rust.lang.core.psi.RsPathExpr
import org.rust.lang.core.psi.RsRetExpr
import org.rust.lang.core.psi.RsStructItem
import org.rust.lang.core.psi.RsStructLiteral
import org.rust.lang.core.psi.RsTraitAlias
import org.rust.lang.core.psi.RsTraitItem
import org.rust.lang.core.psi.RsTraitRef
import org.rust.lang.core.psi.RsTypeAlias
import org.rust.lang.core.psi.RsTypeParamBounds
import org.rust.lang.core.psi.RsTypeParameter
import org.rust.lang.core.psi.RsUseItem
import org.rust.lang.core.psi.RsValueParameter
import org.rust.lang.core.psi.RsWhileExpr
import org.rust.lang.core.psi.ext.RsVisibilityOwner
import org.rust.lang.core.psi.ext.expandedMembers
import org.rust.lang.core.psi.ext.functions
import org.rust.lang.core.psi.ext.isAsync
import org.rust.lang.core.psi.ext.isTest
import org.rust.lang.doc.psi.RsDocComment

/** Loaded only with the JetBrains Rust plugin (META-INF/dev.insight.workbench-call-graph-rust.xml). */
class RustCallGraphSupport : CallGraphPsiSupport {
    override fun supportsFile(file: PsiFile) = file is RsFile

    override fun supportsLanguage(language: Language) = language.isKindOf(RsLanguage)

    override fun controlNode(element: PsiElement): ControlNode =
        when (element) {
            is RsIfExpr -> IF
            is RsMatchExpr -> SWITCH
            is RsMatchArm -> CASE
            is RsForExpr, is RsWhileExpr, is RsLoopExpr -> LOOP
            is RsBlock, is RsBlockExpr, is RsElseBranch, is RsExprStmt -> BLOCK
            is RsLambdaExpr -> LAMBDA
            is RsRetExpr -> RETURN
            else -> OTHER
        }

    override fun isVisible(element: PsiElement): Boolean? = (element as? RsVisibilityOwner)?.isPublic

    override fun docComment(element: PsiElement): PsiElement? =
        generateSequence(element.firstChild) { it.nextSibling }.firstOrNull { it !is PsiWhiteSpace } as? RsDocComment
            ?: (commentAbove(element) as? RsDocComment) ?: super.docComment(element)

    override fun explorationSource(element: PsiElement): PsiElement? {
        if (element !is RsPatBinding) return null
        // Follow only the binding's pattern, stopping before any enclosing body or unrelated expression.
        return generateSequence(element.parent) { it.parent }
            .dropWhile {
                it is RsPat || it is RsPatField || it is RsPatFieldFull
            }.firstOrNull()
            ?.takeIf { it is RsLetDecl || it is RsLetExpr || it is RsValueParameter }
    }

    override fun keepGapWhole(element: PsiElement): Boolean =
        when (element) {
            is RsStructItem, is RsEnumItem, is RsTypeAlias, is RsTraitAlias -> true
            is RsTraitItem ->
                element.members
                    ?.expandedMembers
                    ?.functions
                    ?.all { it.isAbstract } != false
            else -> false
        }

    // Closures have no declaration node; their calls belong to the enclosing function.
    override fun isFunction(element: PsiElement) = element is RsFunction

    override fun isConstant(element: PsiElement): Boolean = element is RsConstant && element.const != null

    override fun symbolKind(element: PsiElement): SymbolKind? =
        when (element) {
            is RsFunction -> SymbolKind.FUNCTION
            is RsStructItem, is RsEnumItem, is RsTraitItem, is RsTypeAlias -> SymbolKind.CLASS
            is RsNamedFieldDecl, is RsEnumVariant -> SymbolKind.PROPERTY
            is RsConstant -> SymbolKind.VARIABLE
            is RsImplItem, is RsModItem -> SymbolKind.SYMBOL
            is RsTypeParameter, is RsConstParameter -> SymbolKind.PARAMETER
            // Bindings cover destructured parameters and locals without duplicating parameter wrappers.
            is RsPatBinding ->
                if (PsiTreeUtil.getParentOfType(element, RsValueParameter::class.java) != null) {
                    SymbolKind.PARAMETER
                } else {
                    SymbolKind.VARIABLE
                }
            else -> null
        }

    override fun symbolTraits(element: PsiElement): Set<SymbolTrait> =
        when (element) {
            is RsTraitItem -> setOf(SymbolTrait.INTERFACE)
            is RsEnumItem -> setOf(SymbolTrait.ENUM)
            is RsStructItem -> setOf(SymbolTrait.STRUCT)
            is RsTypeAlias -> setOf(SymbolTrait.TYPE_ALIAS)
            is RsImplItem -> setOf(SymbolTrait.IMPL)
            is RsFunction ->
                setOfNotNull(
                    // Rust has no constructors; an associated `new` is the convention.
                    SymbolTrait.CONSTRUCTOR.takeIf { element.name == "new" && element.parent is RsMembers },
                    SymbolTrait.ASYNC.takeIf { element.isAsync },
                    SymbolTrait.TEST.takeIf { element.isTest },
                )
            is RsLambdaExpr -> setOf(SymbolTrait.LAMBDA)
            else -> emptySet()
        }

    override fun relationKind(element: PsiElement): RelationKind? =
        when (element) {
            is RsUseItem, is RsExternCrateItem, is RsModDeclItem -> RelationKind.IMPORT
            is RsTraitRef -> RelationKind.INHERITS.takeIf { element.parent is RsImplItem }
            is RsTypeParamBounds -> RelationKind.INHERITS.takeIf { element.parent is RsTraitItem }
            else -> null
        }

    override fun resolveCall(element: PsiElement): PsiElement? = callSite(element)?.targets?.firstOrNull()

    override fun superMethods(element: PsiElement): List<PsiElement> =
        try {
            val function = element as? RsFunction ?: return emptyList()
            val name = function.name ?: return emptyList()
            val implItem = (function.parent as? RsMembers)?.parent as? RsImplItem ?: return emptyList()
            val traitRef = implItem.traitRef ?: return emptyList()
            val trait =
                (
                    traitRef.path.references
                        .flatMap(::resolveTargets)
                        .firstOrNull { it is RsTraitItem }
                        ?: traitRef.path.reference?.resolve()
                ) as? RsTraitItem ?: return emptyList()
            val members = trait.members ?: return emptyList()
            members.expandedMembers.functions.filter { it.name == name }
        } catch (e: Throwable) {
            if (e is CancellationException || e is ControlFlowException) throw e
            emptyList()
        }

    override fun callSite(element: PsiElement): CallResolution? {
        val callee: PsiElement
        val receiver: PsiElement?
        when (element) {
            is RsCallExpr -> {
                callee = (element.expr as? RsPathExpr)?.path ?: element.expr
                receiver = null
            }
            is RsMethodCallExpr -> {
                callee = element.methodCall
                receiver = element.receiver
            }
            is RsStructLiteral -> {
                callee = element.path
                receiver = null
            }
            else -> return null
        }
        val targets =
            callee.references
                .flatMap(::resolveTargets)
                .filter {
                    isFunction(it) || it is RsStructItem || it is RsEnumVariant
                }.distinct()
        // Keep unresolved calls as source occurrences; the shared graph also follows callable bindings.
        return CallResolution(callee, targets, receiver)
    }
}
