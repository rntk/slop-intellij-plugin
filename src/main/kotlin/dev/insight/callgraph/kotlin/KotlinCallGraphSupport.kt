package dev.insight.callgraph.kotlin

import com.intellij.lang.Language
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.callgraph.CallGraphAnalyzer
import dev.insight.callgraph.CallGraphPsiSupport
import dev.insight.callgraph.CallResolution
import dev.insight.callgraph.ControlNode
import dev.insight.callgraph.ControlNode.BLOCK
import dev.insight.callgraph.ControlNode.CASE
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
import dev.insight.graph.CallOperation
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.graph.SymbolTrait
import org.jetbrains.kotlin.asJava.LightClassUtil
import org.jetbrains.kotlin.asJava.elements.KtLightElement
import org.jetbrains.kotlin.idea.KotlinLanguage
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtSuperTypeListEntry
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeParameter
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression

/**
 * Loaded only when the Kotlin plugin is present (see META-INF/dev.insight.workbench-call-graph-kotlin.xml).
 * Uses PSI references only, which work in both K1 and K2 modes.
 */
class KotlinCallGraphSupport : CallGraphPsiSupport {
    override fun supportsFile(file: com.intellij.psi.PsiFile) = file is KtFile

    override fun supportsLanguage(language: Language) = language.isKindOf(KotlinLanguage.INSTANCE)

    override fun controlNode(element: PsiElement): ControlNode =
        when (element) {
            is KtIfExpression -> IF
            is KtWhenExpression -> SWITCH
            is KtWhenEntry -> CASE
            is KtTryExpression -> TRY
            is KtCatchClause -> HANDLER
            is KtLoopExpression -> LOOP
            is KtBlockExpression, is KtContainerNode -> BLOCK
            is KtLambdaExpression, is KtFunctionLiteral -> LAMBDA
            is KtReturnExpression -> if (element.getTargetLabel() == null) RETURN else OTHER
            is KtThrowExpression -> THROW
            else -> OTHER
        }

    override fun isVisible(element: PsiElement): Boolean? =
        (element as? KtModifierListOwner)?.let {
            !it.hasModifier(KtTokens.PRIVATE_KEYWORD) && !it.hasModifier(KtTokens.INTERNAL_KEYWORD)
        }

    override fun overrides(element: PsiElement): Boolean = (element as? KtModifierListOwner)?.hasModifier(KtTokens.OVERRIDE_KEYWORD) == true

    override fun docComment(element: PsiElement): PsiElement? = (element as? KtDeclaration)?.docComment ?: super.docComment(element)

    override fun packageName(file: PsiFile): String = (file as? KtFile)?.packageFqName?.asString().orEmpty()

    override fun explorationSource(element: PsiElement): PsiElement? =
        when (element) {
            is KtDestructuringDeclarationEntry -> element.parent as? KtDestructuringDeclaration
            else -> null
        }

    override fun keepGapWhole(element: PsiElement): Boolean =
        when (element) {
            is KtTypeAlias -> true
            is KtClassOrObject -> isDeclarationOnly(element)
            else -> false
        }

    private fun isDeclarationOnly(element: KtClassOrObject): Boolean =
        element !is KtEnumEntry &&
            element.name != null &&
            element.getAnonymousInitializers().isEmpty() &&
            element.primaryConstructorParameters.none { hasExecutableValue(it.defaultValue) } &&
            element.declarations.all { declaration ->
                when (declaration) {
                    is KtNamedFunction -> !declaration.hasBody()
                    is KtSecondaryConstructor -> !declaration.hasBody()
                    is KtProperty -> declaration.accessors.none { it.hasBody() } && !hasExecutableValue(declaration.initializer)
                    is KtEnumEntry -> declaration.declarations.isEmpty()
                    is KtClassOrObject -> isDeclarationOnly(declaration)
                    else -> true
                }
            }

    private fun hasExecutableValue(expression: KtExpression?): Boolean =
        PsiTreeUtil.findChildOfAnyType(
            expression,
            KtLambdaExpression::class.java,
            KtNamedFunction::class.java,
            KtObjectLiteralExpression::class.java,
        ) != null

    override fun isConstant(element: PsiElement): Boolean =
        element is KtProperty && element.hasModifier(org.jetbrains.kotlin.lexer.KtTokens.CONST_KEYWORD)

    override fun symbolKind(element: PsiElement): SymbolKind? =
        when {
            element is KtClassOrObject && element.name != null -> SymbolKind.CLASS
            isFunction(element) -> SymbolKind.FUNCTION
            element is KtProperty -> if (element.isLocal) SymbolKind.VARIABLE else SymbolKind.PROPERTY
            element is KtParameter -> if (element.hasValOrVar()) SymbolKind.PROPERTY else SymbolKind.PARAMETER
            element is KtTypeParameter -> SymbolKind.PARAMETER
            element is KtDestructuringDeclarationEntry -> SymbolKind.VARIABLE
            element is KtTypeAlias -> SymbolKind.SYMBOL
            else -> null
        }

    override fun symbolTraits(element: PsiElement): Set<SymbolTrait> =
        when (element) {
            is KtClass ->
                setOfNotNull(
                    SymbolTrait.INTERFACE.takeIf { element.isInterface() },
                    SymbolTrait.ENUM.takeIf { element.isEnum() },
                    SymbolTrait.STRUCT.takeIf { element.isData() || element.isValue() || element.isInline() },
                )
            is KtObjectDeclaration -> if (element.isObjectLiteral()) emptySet() else setOf(SymbolTrait.OBJECT)
            is KtConstructor<*> -> setOf(SymbolTrait.CONSTRUCTOR)
            is KtNamedFunction ->
                setOfNotNull(
                    SymbolTrait.ASYNC.takeIf { element.hasModifier(org.jetbrains.kotlin.lexer.KtTokens.SUSPEND_KEYWORD) },
                    SymbolTrait.TEST.takeIf { element.annotationEntries.any { it.shortName?.asString()?.endsWith("Test") == true } },
                    SymbolTrait.LAMBDA.takeIf { element.name == null },
                )
            is KtLambdaExpression -> setOf(SymbolTrait.LAMBDA)
            is KtTypeAlias -> setOf(SymbolTrait.TYPE_ALIAS)
            else -> emptySet()
        }

    override fun relationKind(element: PsiElement): RelationKind? =
        when (element) {
            is KtImportDirective -> RelationKind.IMPORT
            is KtSuperTypeListEntry -> RelationKind.INHERITS
            else -> null
        }

    override fun isFunction(element: PsiElement) =
        when (element) {
            is KtNamedFunction -> element.name != null
            is KtConstructor<*> -> true
            is KtPropertyAccessor -> element.hasBody()
            else -> false
        }

    override fun resolveCall(element: PsiElement): PsiElement? {
        val callee =
            when (element) {
                is KtAnnotationEntry -> null
                is KtCallElement -> element.calleeExpression
                is KtCallableReferenceExpression -> element.callableReference
                is KtBinaryExpression -> element.operationReference
                else -> null
            } ?: return null
        return callee.references.firstNotNullOfOrNull { reference ->
            when (val target = reference.resolve()) {
                is KtClass -> target.primaryConstructor
                else -> target
            }
        }
    }

    override fun unwrap(element: PsiElement): PsiElement? = (element as? KtLightElement<*, *>)?.kotlinOrigin

    override fun callSite(element: PsiElement): CallResolution? {
        val callee =
            when (element) {
                is KtAnnotationEntry -> null
                is KtCallElement -> element.calleeExpression
                is KtCallableReferenceExpression -> element.callableReference
                // Only resolved overloaded operators are calls; ordinary arithmetic is left as source.
                is KtBinaryExpression -> element.operationReference.takeIf { resolveCall(element) != null }
                else -> null
            } ?: return null
        // `value(x)` on a value with `operator fun invoke` is resolved by the call expression's own reference, not the callee's.
        val references = callee.references.toList() + if (element is KtCallExpression) element.references.toList() else emptyList()
        val targets =
            references
                .flatMap(::resolveTargets)
                .filter { !isFunctionTypeInvoke(it) && (CallGraphAnalyzer.isFunction(it) || it is KtClassOrObject) }
                .map { target ->
                    if (target is KtClass) target.primaryConstructor ?: target else target
                }.distinct()
        val receiver =
            if (element is KtCallableReferenceExpression) {
                element.receiverExpression
            } else {
                (element.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression === element }?.receiverExpression
            }
        return CallResolution(
            callee,
            targets,
            receiver,
            if (element is KtCallableReferenceExpression) CallOperation.CALLABLE_REFERENCE else CallOperation.INVOKE,
        )
    }

    /** `invoke` of a built-in function type (`(String) -> Unit`): the binding called is the useful destination, not the stdlib. */
    private fun isFunctionTypeInvoke(target: PsiElement): Boolean {
        val owner =
            when (target) {
                is KtNamedFunction -> (target.parent?.parent as? KtClassOrObject)?.fqName?.asString()
                is com.intellij.psi.PsiMethod -> target.containingClass?.qualifiedName
                else -> null
            } ?: return false
        return owner.startsWith("kotlin.jvm.functions.") || owner.matches(Regex("""kotlin\.(reflect\.K|Suspend)?Function\d*"""))
    }

    override fun superMethods(element: PsiElement): List<PsiElement> {
        val function = element as? KtNamedFunction ?: return emptyList()
        return LightClassUtil.getLightClassMethods(function).flatMap { it.findSuperMethods().toList() }
    }
}
