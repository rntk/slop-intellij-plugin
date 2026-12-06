package dev.insight.callgraph.python

import com.intellij.lang.Language
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiReference
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.python.PythonLanguage
import com.jetbrains.python.psi.PyArgumentList
import com.jetbrains.python.psi.PyAssignmentStatement
import com.jetbrains.python.psi.PyAugAssignmentStatement
import com.jetbrains.python.psi.PyCallExpression
import com.jetbrains.python.psi.PyCaseClause
import com.jetbrains.python.psi.PyClass
import com.jetbrains.python.psi.PyComprehensionElement
import com.jetbrains.python.psi.PyConditionalExpression
import com.jetbrains.python.psi.PyConditionalStatementPart
import com.jetbrains.python.psi.PyDecorator
import com.jetbrains.python.psi.PyDocStringOwner
import com.jetbrains.python.psi.PyElement
import com.jetbrains.python.psi.PyEllipsisLiteralExpression
import com.jetbrains.python.psi.PyElsePart
import com.jetbrains.python.psi.PyExceptPart
import com.jetbrains.python.psi.PyExpressionStatement
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyIfPart
import com.jetbrains.python.psi.PyIfStatement
import com.jetbrains.python.psi.PyImportElement
import com.jetbrains.python.psi.PyImportStatementBase
import com.jetbrains.python.psi.PyLambdaExpression
import com.jetbrains.python.psi.PyLoopStatement
import com.jetbrains.python.psi.PyMatchStatement
import com.jetbrains.python.psi.PyNamedParameter
import com.jetbrains.python.psi.PyParameter
import com.jetbrains.python.psi.PyPassStatement
import com.jetbrains.python.psi.PyQualifiedExpression
import com.jetbrains.python.psi.PyRaiseStatement
import com.jetbrains.python.psi.PyReferenceExpression
import com.jetbrains.python.psi.PyReferenceOwner
import com.jetbrains.python.psi.PyReturnStatement
import com.jetbrains.python.psi.PyStatement
import com.jetbrains.python.psi.PyStatementList
import com.jetbrains.python.psi.PyStringLiteralExpression
import com.jetbrains.python.psi.PyTargetExpression
import com.jetbrains.python.psi.PyTryExceptStatement
import com.jetbrains.python.psi.PyTryPart
import com.jetbrains.python.psi.PyTypeAliasStatement
import com.jetbrains.python.psi.PyTypeDeclarationStatement
import com.jetbrains.python.psi.PyWithItem
import com.jetbrains.python.psi.resolve.PyResolveContext
import com.jetbrains.python.psi.types.TypeEvalContext
import com.jetbrains.python.pyi.PyiUtil
import dev.insight.callgraph.CallGraphPsiSupport
import dev.insight.callgraph.CallResolution
import dev.insight.callgraph.ControlNode
import dev.insight.callgraph.ControlNode.BLOCK
import dev.insight.callgraph.ControlNode.CASE
import dev.insight.callgraph.ControlNode.CONDITIONAL
import dev.insight.callgraph.ControlNode.ELSE_PART
import dev.insight.callgraph.ControlNode.HANDLER
import dev.insight.callgraph.ControlNode.IF
import dev.insight.callgraph.ControlNode.IF_PART
import dev.insight.callgraph.ControlNode.LAMBDA
import dev.insight.callgraph.ControlNode.LOOP
import dev.insight.callgraph.ControlNode.OTHER
import dev.insight.callgraph.ControlNode.RAISE
import dev.insight.callgraph.ControlNode.RETURN
import dev.insight.callgraph.ControlNode.SWITCH
import dev.insight.callgraph.ControlNode.TRY
import dev.insight.callgraph.resolveTargets
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.graph.SymbolTrait

/**
 * Loaded only when the Python plugin is present (see META-INF/dev.insight.workbench-call-graph-python.xml).
 * Repeated assignments to the same name in one scope produce a single VARIABLE/PROPERTY node (the first one).
 */
class PythonCallGraphSupport : CallGraphPsiSupport {
    override fun supportsFile(file: PsiFile) = file is PyFile

    override fun supportsLanguage(language: Language) = language.isKindOf(PythonLanguage.getInstance())

    override fun controlNode(element: PsiElement): ControlNode =
        when (element) {
            is PyIfStatement -> IF
            is PyIfPart -> IF_PART
            is PyElsePart -> ELSE_PART
            is PyConditionalExpression -> CONDITIONAL
            is PyMatchStatement -> SWITCH
            is PyCaseClause -> CASE
            is PyTryExceptStatement -> TRY
            is PyExceptPart -> HANDLER
            is PyLoopStatement -> LOOP
            is PyStatementList, is PyConditionalStatementPart, is PyTryPart -> BLOCK
            is PyLambdaExpression -> LAMBDA
            is PyReturnStatement -> RETURN
            is PyRaiseStatement -> RAISE
            else -> OTHER
        }

    override fun isVisible(element: PsiElement): Boolean? =
        (element as? PsiNamedElement)?.name?.let { name ->
            !name.startsWith("_") || (name.startsWith("__") && name.endsWith("__"))
        }

    override fun docComment(element: PsiElement): PsiElement? =
        (element as? PyDocStringOwner)?.docStringExpression?.takeUnless { literal ->
            literal.stringElements.any { it.isFormatted || it.isTemplate }
        }

    override fun isBodyDelimiter(token: PsiElement): Boolean = token.textMatches(":")

    override fun explorationSource(element: PsiElement): PsiElement? {
        if (element !is PyTargetExpression) return null
        // The target alone excludes its annotation and RHS, including multiline calls and their arguments.
        return PsiTreeUtil.getParentOfType(element, PyWithItem::class.java)
            ?: PsiTreeUtil.getParentOfType(element, PyStatement::class.java)?.takeIf {
                it is PyAssignmentStatement || it is PyTypeDeclarationStatement || it is PyAugAssignmentStatement
            }
    }

    override fun navigationReferences(element: PsiElement): List<PsiReference>? {
        if (element !is PyReferenceOwner) return null
        val context = TypeEvalContext.userInitiated(element.project, element.containingFile)
        return listOf(element.getReference(PyResolveContext.defaultContext(context)))
    }

    override fun keepGapWhole(element: PsiElement): Boolean =
        when (element) {
            is PyTypeAliasStatement -> true
            is PyClass -> isDeclarationOnly(element)
            else -> false
        }

    private fun isDeclarationOnly(element: PyClass): Boolean =
        element.statementList.statements.let { statements ->
            statements.isNotEmpty() &&
                statements.all { statement ->
                    when (statement) {
                        is PyTypeDeclarationStatement, is PyPassStatement -> true
                        is PyAssignmentStatement ->
                            PsiTreeUtil.findChildOfType(statement.assignedValue, PyLambdaExpression::class.java) ==
                                null
                        is PyExpressionStatement ->
                            statement.expression.let {
                                it is PyStringLiteralExpression ||
                                    it is PyEllipsisLiteralExpression
                            }
                        is PyFunction -> isStubFunction(statement)
                        is PyClass -> isDeclarationOnly(statement)
                        else -> false
                    }
                }
        }

    private fun isStubFunction(function: PyFunction): Boolean =
        function.statementList.statements.let { statements ->
            statements.isNotEmpty() &&
                statements.all { statement ->
                    statement is PyPassStatement ||
                        (
                            statement is PyExpressionStatement &&
                                statement.expression.let { it is PyStringLiteralExpression || it is PyEllipsisLiteralExpression }
                        )
                }
        }

    override fun isFunction(element: PsiElement) = element is PyFunction

    override fun symbolKind(element: PsiElement): SymbolKind? =
        when (element) {
            is PyClass -> SymbolKind.CLASS
            is PyFunction -> SymbolKind.FUNCTION
            is PyNamedParameter -> SymbolKind.PARAMETER.takeUnless { isImplicit(element) }
            is PyTypeAliasStatement -> SymbolKind.SYMBOL
            is PyTargetExpression -> targetKind(element)
            else -> null
        }

    override fun symbolTraits(element: PsiElement): Set<SymbolTrait> =
        when (element) {
            is PyClass -> {
                val bases = element.superClassExpressions.map { it.text.substringAfterLast('.') }
                setOfNotNull(
                    SymbolTrait.ENUM.takeIf { bases.any { it.endsWith("Enum") || it == "Flag" || it == "IntFlag" } },
                    SymbolTrait.INTERFACE.takeIf { bases.any { it == "Protocol" || it == "ABC" || it.startsWith("Protocol[") } },
                    SymbolTrait.STRUCT.takeIf {
                        element.decoratorList
                            ?.decorators
                            .orEmpty()
                            .any { it.name in STRUCT_DECORATORS } ||
                            bases.any { it == "NamedTuple" || it == "TypedDict" || it == "BaseModel" }
                    },
                )
            }
            is PyFunction -> {
                val name = element.name.orEmpty()
                val method = element.containingClass != null
                setOfNotNull(
                    SymbolTrait.CONSTRUCTOR.takeIf { method && name == "__init__" },
                    SymbolTrait.ASYNC.takeIf { element.isAsync },
                    SymbolTrait.TEST.takeIf { name.startsWith("test") },
                )
            }
            is PyLambdaExpression -> setOf(SymbolTrait.LAMBDA)
            is PyTypeAliasStatement -> setOf(SymbolTrait.TYPE_ALIAS)
            else -> emptySet()
        }

    override fun relationKind(element: PsiElement): RelationKind? =
        when {
            element is PyImportStatementBase -> RelationKind.IMPORT
            element is PyArgumentList && element.parent is PyClass -> RelationKind.INHERITS
            else -> null
        }

    override fun unwrapImport(element: PsiElement): PsiElement? {
        if (element is PyImportElement || element.parent is PyImportElement) {
            val importElement = element as? PyImportElement ?: element.parent as PyImportElement
            val reference = importElement.importReferenceExpression ?: return null
            return navigationReferences(reference)
                .orEmpty()
                .flatMap(::resolveTargets)
                .firstOrNull()
                ?.takeUnless { it === element }
        }
        return null
    }

    /** References to later assignments still belong to the binding's first declaration in this scope. */
    override fun unwrap(element: PsiElement): PsiElement? {
        val target = element as? PyTargetExpression ?: return null
        val name = nameOf(target) ?: return null
        val canonical =
            if (target.qualifier != null) {
                target.containingClass?.let { owner ->
                    owner.findClassAttribute(name, false, null) ?: owner.findInstanceAttribute(name, false)
                }
            } else {
                val scope =
                    PsiTreeUtil.getParentOfType(
                        target,
                        PyFunction::class.java,
                        PyClass::class.java,
                        PyFile::class.java,
                        PyLambdaExpression::class.java,
                        PyComprehensionElement::class.java,
                    )
                if (scope == null || scope is PyLambdaExpression || scope is PyComprehensionElement) {
                    null
                } else {
                    (scope as? PyFunction)?.parameterList?.findParameterByName(name) ?: firstTargets(scope)[name]
                }
            }
        return canonical?.takeUnless { it === target }
    }

    /** Callee of a call; constructor calls resolve to `__init__`, or to the class when it has none. Decorators are skipped. */
    override fun resolveCall(element: PsiElement): PsiElement? = callSite(element)?.targets?.firstOrNull()

    override fun callSite(element: PsiElement): CallResolution? {
        if (element !is PyCallExpression || element is PyDecorator) return null
        val expression = element.callee ?: return null
        // Graph exploration is a user-initiated navigation action. codeAnalysis limits inference
        // outside this file, losing e.g. the return type of an unannotated imported factory.
        val context = TypeEvalContext.userInitiated(element.project, element.containingFile)

        fun targets(resolveContext: PyResolveContext) =
            element
                .multiResolveCalleeFunction(resolveContext)
                .toList()
                .ifEmpty {
                    if (expression is PyReferenceOwner) {
                        resolveTargets(expression.getReference(resolveContext))
                    } else {
                        expression.references.flatMap(::resolveTargets)
                    }
                }.filter { it is PyFunction || it is PyClass }
                .map {
                    // Navigate to the implementation behind a .pyi stub, as Go to Declaration does; keep the stub when there is none.
                    val declaration = if (it is PyClass) it.findInitOrNew(true, context) ?: it else it
                    (declaration as? PyElement)?.let(PyiUtil::getOriginalElement) ?: declaration
                }.distinct()
        val strict = targets(PyResolveContext.defaultContext(context))
        // The editor's references (PyBaseElementImpl.findReferenceAt) and Call Hierarchy use implicitContext: when the receiver's
        // type is unknown, members are matched by name. Use it only as a fallback; generic names become choices for the user.
        val implicit =
            if (strict.isEmpty() && expression is PyQualifiedExpression && expression.isQualified) {
                targets(PyResolveContext.implicitContext(context))
            } else {
                emptyList()
            }
        val specific = implicit.size <= MAX_BY_NAME
        val receiver = (expression as? PyReferenceExpression)?.qualifier
        return CallResolution(
            expression,
            strict.ifEmpty { if (specific) implicit else emptyList() },
            receiver,
            receiverType = receiver?.let { context.getType(it)?.name },
            byName = strict.isEmpty() && specific && implicit.isNotEmpty(),
            choices = if (specific) emptyList() else implicit,
        )
    }

    // Python's own name/self accessors are experimental API (PyAst*); platform PSI calls stay stable across releases.
    private fun nameOf(element: PsiNamedElement): String? = element.name

    /** The implicit first parameter of a method (`self`/`cls`). */
    private fun isImplicit(parameter: PyNamedParameter): Boolean {
        val function = parameter.parent?.parent as? PyFunction ?: return false
        return nameOf(parameter) in setOf("self", "cls") &&
            PsiTreeUtil.getPrevSiblingOfType(parameter, PyParameter::class.java) == null &&
            PsiTreeUtil.getParentOfType(function, PyClass::class.java, true, PyFunction::class.java) != null
    }

    private fun targetKind(target: PyTargetExpression): SymbolKind? {
        if (target.parent is PyImportElement) return null
        val name = nameOf(target) ?: return null
        if (target.qualifier != null) {
            val owner = target.containingClass ?: return null
            val isFirst = owner.findInstanceAttribute(name, false) === target && owner.findClassAttribute(name, false, null) == null
            return SymbolKind.PROPERTY.takeIf { isFirst }
        }
        val scope =
            PsiTreeUtil.getParentOfType(
                target,
                PyFunction::class.java,
                PyClass::class.java,
                PyFile::class.java,
                PyLambdaExpression::class.java,
                PyComprehensionElement::class.java,
            ) ?: return null
        if (scope is PyLambdaExpression || scope is PyComprehensionElement) return null
        if (scope is PyFunction && scope.parameterList.findParameterByName(name) != null) return null
        if (firstTargets(scope)[name] !== target) return null
        return if (scope is PyClass) SymbolKind.PROPERTY else SymbolKind.VARIABLE
    }

    private fun firstTargets(scope: PsiElement): Map<String, PyTargetExpression> =
        CachedValuesManager.getCachedValue(scope) {
            val result = linkedMapOf<String, PyTargetExpression>()

            fun walk(element: PsiElement) {
                var child = element.firstChild
                while (child != null) {
                    when (child) {
                        is PyFunction, is PyClass, is PyLambdaExpression, is PyComprehensionElement, is PyImportStatementBase -> {}
                        is PyTargetExpression -> if (child.qualifier == null) nameOf(child)?.let { result.putIfAbsent(it, child) }
                        else -> walk(child)
                    }
                    child = child.nextSibling
                }
            }
            walk(scope)
            CachedValueProvider.Result.create<Map<String, PyTargetExpression>>(result, PsiModificationTracker.MODIFICATION_COUNT)
        }

    private companion object {
        /** Name matches beyond this are too generic (`get`, `run`) to present as a call target. */
        const val MAX_BY_NAME = 3
    }
}

private val STRUCT_DECORATORS = setOf("dataclass", "attrs", "define", "frozen", "attr.s")
