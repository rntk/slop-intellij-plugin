package dev.insight.callgraph.java

import com.intellij.lang.Language
import com.intellij.lang.java.JavaLanguage
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiBlockStatement
import com.intellij.psi.PsiCall
import com.intellij.psi.PsiCatchSection
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiDocCommentOwner
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiField
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiImportStatementBase
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiLoopStatement
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiReferenceList
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiSwitchBlock
import com.intellij.psi.PsiSwitchLabelStatement
import com.intellij.psi.PsiSwitchLabeledRuleStatement
import com.intellij.psi.PsiThrowStatement
import com.intellij.psi.PsiTryStatement
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiVariable
import com.intellij.psi.SyntheticElement
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.callgraph.CallGraphPsiSupport
import dev.insight.callgraph.CallResolution
import dev.insight.callgraph.ControlNode
import dev.insight.callgraph.ControlNode.BLOCK
import dev.insight.callgraph.ControlNode.CASE
import dev.insight.callgraph.ControlNode.CONDITIONAL
import dev.insight.callgraph.ControlNode.HANDLER
import dev.insight.callgraph.ControlNode.IF
import dev.insight.callgraph.ControlNode.LABEL
import dev.insight.callgraph.ControlNode.LAMBDA
import dev.insight.callgraph.ControlNode.LOOP
import dev.insight.callgraph.ControlNode.OTHER
import dev.insight.callgraph.ControlNode.RETURN
import dev.insight.callgraph.ControlNode.SWITCH
import dev.insight.callgraph.ControlNode.THROW
import dev.insight.callgraph.ControlNode.TRY
import dev.insight.callgraph.resolveCandidates
import dev.insight.graph.CallOperation
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.graph.SymbolTrait

/** Loaded only when the Java plugin is present (see META-INF/dev.insight.workbench-call-graph-java.xml). */
class JavaCallGraphSupport : CallGraphPsiSupport {
    override fun supportsFile(file: PsiFile) = file is PsiJavaFile

    override fun supportsLanguage(language: Language) = language.isKindOf(JavaLanguage.INSTANCE)

    override fun controlNode(element: PsiElement): ControlNode =
        when (element) {
            is PsiIfStatement -> IF
            is PsiConditionalExpression -> CONDITIONAL
            is PsiSwitchBlock -> SWITCH
            is PsiSwitchLabeledRuleStatement -> CASE
            is PsiSwitchLabelStatement -> LABEL
            is PsiTryStatement -> TRY
            is PsiCatchSection -> HANDLER
            is PsiLoopStatement -> LOOP
            is PsiCodeBlock, is PsiBlockStatement -> BLOCK
            is PsiLambdaExpression -> LAMBDA
            is PsiReturnStatement -> RETURN
            is PsiThrowStatement -> THROW
            else -> OTHER
        }

    override fun isVisible(element: PsiElement): Boolean? =
        (element as? PsiModifierListOwner)?.let {
            it.hasModifierProperty(PsiModifier.PUBLIC) || it.hasModifierProperty(PsiModifier.PROTECTED)
        }

    override fun overrides(element: PsiElement): Boolean =
        element is PsiMethod &&
            (element.modifierList.annotations.any(::isOverrideAnnotation) || superMethods(element).isNotEmpty())

    private fun isOverrideAnnotation(annotation: PsiAnnotation): Boolean =
        annotation.nameReferenceElement?.referenceName == "Override" &&
            annotation.qualifiedName.let { it == "java.lang.Override" || it == "Override" || it == null }

    override fun docComment(element: PsiElement): PsiElement? = (element as? PsiDocCommentOwner)?.docComment ?: super.docComment(element)

    override fun packageName(file: PsiFile): String = (file as? PsiJavaFile)?.packageName.orEmpty()

    override fun keepGapWhole(element: PsiElement): Boolean =
        element is PsiClass && element !is PsiTypeParameter && element !is PsiAnonymousClass && isDeclarationOnly(element)

    private fun isDeclarationOnly(element: PsiClass): Boolean =
        element.initializers.isEmpty() &&
            element.methods.all { it is SyntheticElement || it.body == null } &&
            element.fields.none {
                PsiTreeUtil.findChildOfAnyType(it, PsiLambdaExpression::class.java, PsiAnonymousClass::class.java) != null
            } &&
            element.innerClasses.all(::isDeclarationOnly)

    override fun isConstant(element: PsiElement): Boolean =
        element is PsiEnumConstant ||
            (element is PsiField && element.hasModifierProperty(PsiModifier.STATIC) && element.hasModifierProperty(PsiModifier.FINAL))

    override fun symbolKind(element: PsiElement): SymbolKind? =
        when (element) {
            is PsiTypeParameter -> SymbolKind.PARAMETER
            is PsiClass -> SymbolKind.CLASS
            is PsiMethod -> SymbolKind.FUNCTION
            is PsiField -> SymbolKind.PROPERTY
            is PsiParameter -> SymbolKind.PARAMETER
            is PsiVariable -> SymbolKind.VARIABLE
            else -> null
        }

    override fun symbolTraits(element: PsiElement): Set<SymbolTrait> =
        when (element) {
            is PsiTypeParameter, is PsiAnonymousClass -> emptySet()
            is PsiClass ->
                setOfNotNull(
                    SymbolTrait.INTERFACE.takeIf { element.isInterface && !element.isAnnotationType },
                    SymbolTrait.ENUM.takeIf { element.isEnum },
                    SymbolTrait.STRUCT.takeIf { element.isRecord },
                )
            is PsiMethod ->
                setOfNotNull(
                    SymbolTrait.CONSTRUCTOR.takeIf { element.isConstructor },
                    SymbolTrait.TEST.takeIf {
                        element.modifierList.annotations.any { it.nameReferenceElement?.referenceName?.endsWith("Test") == true }
                    },
                )
            is PsiLambdaExpression -> setOf(SymbolTrait.LAMBDA)
            else -> emptySet()
        }

    override fun relationKind(element: PsiElement): RelationKind? =
        when (element) {
            is PsiImportStatementBase -> RelationKind.IMPORT
            is PsiReferenceList ->
                if (element.role == PsiReferenceList.Role.EXTENDS_LIST ||
                    element.role == PsiReferenceList.Role.IMPLEMENTS_LIST
                ) {
                    RelationKind.INHERITS
                } else {
                    null
                }
            else -> null
        }

    override fun isFunction(element: PsiElement) = element is PsiMethod

    override fun superMethods(element: PsiElement): List<PsiElement> = (element as? PsiMethod)?.findSuperMethods()?.toList().orEmpty()

    // A call whose arguments fit no candidate still resolves to its candidates, flagged invalid; they are not call targets.
    override fun resolveCall(element: PsiElement): PsiElement? =
        when (element) {
            is PsiCall -> element.resolveMethodGenerics().takeIf { it.isValidResult }?.element
            is PsiMethodReferenceExpression -> resolveCandidates(element).targets.firstOrNull() as? PsiMethod
            else -> null
        }

    override fun callSite(element: PsiElement): CallResolution? =
        when (element) {
            is PsiMethodCallExpression ->
                resolveCandidates(element.methodExpression).let { candidates ->
                    CallResolution(
                        element.methodExpression,
                        candidates.targets,
                        element.methodExpression.qualifierExpression,
                        choices = candidates.rejected,
                    )
                }
            is PsiNewExpression -> newCallSite(element)
            is PsiMethodReferenceExpression ->
                resolveCandidates(element).let { candidates ->
                    CallResolution(
                        element,
                        candidates.targets,
                        element.qualifierExpression,
                        CallOperation.CALLABLE_REFERENCE,
                        choices = candidates.rejected,
                    )
                }
            else -> null
        }

    private fun newCallSite(element: PsiNewExpression): CallResolution {
        val callee = element.classReference ?: element
        val constructor = element.resolveMethodGenerics()
        val method = constructor.element
        if (method != null) {
            return if (constructor.isValidResult) {
                CallResolution(callee, listOf(method))
            } else {
                CallResolution(callee, emptyList(), choices = listOf(method))
            }
        }
        val resolved = (element.classOrAnonymousClassReference ?: element.classReference)?.resolve() as? PsiClass
        // Explicit constructors none of which fit the arguments: the class is named, but no constructor is called.
        if (resolved != null && element.anonymousClass == null && element.argumentList != null && resolved.constructors.isNotEmpty()) {
            return CallResolution(callee, emptyList(), choices = resolved.constructors.toList())
        }
        return CallResolution(callee, listOfNotNull(resolved))
    }
}
