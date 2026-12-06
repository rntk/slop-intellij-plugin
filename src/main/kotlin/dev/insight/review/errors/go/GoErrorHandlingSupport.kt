package dev.insight.review.errors.go

import com.goide.psi.GoBreakStatement
import com.goide.psi.GoCallExpr
import com.goide.psi.GoConditionalExpr
import com.goide.psi.GoContinueStatement
import com.goide.psi.GoDeferStatement
import com.goide.psi.GoElseStatement
import com.goide.psi.GoExprSwitchStatement
import com.goide.psi.GoFallthroughStatement
import com.goide.psi.GoFile
import com.goide.psi.GoForStatement
import com.goide.psi.GoGoStatement
import com.goide.psi.GoGotoStatement
import com.goide.psi.GoIfStatement
import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoReturnStatement
import com.goide.psi.GoSelectStatement
import com.goide.psi.GoTypeSwitchStatement
import com.goide.psi.GoVarDefinition
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.LineMapper
import dev.insight.review.errors.errorRange
import java.util.Collections
import java.util.IdentityHashMap

/** Loaded only when the Go plugin is present (see META-INF/dev.insight.workbench-call-graph-go.xml). */
class GoErrorHandlingSupport : ErrorHandlingLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is GoFile

    override fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange> {
        if (file !is GoFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ErrorHandlingRange>()
        val matchedConditionCalls = Collections.newSetFromMap(IdentityHashMap<GoCallExpr, Boolean>())
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is GoIfStatement -> {
                            inspectIf(element, lines, found, matchedConditionCalls)
                            inspectCondition(element, lines, found)
                        }
                        is GoCallExpr -> if (element !in matchedConditionCalls) inspectCall(element, lines, found)
                        else -> inspectConstruct(element, lines, found)
                    }
                    super.visitElement(element)
                }
            },
        )
        return found
    }

    /** Reports an `if` as a condition, except an `else if`, which belongs to the outermost `if` of its chain. */
    private fun inspectCondition(
        ifStmt: GoIfStatement,
        lines: LineMapper,
        out: MutableList<ErrorHandlingRange>,
    ) {
        if (ifStmt.parent is GoElseStatement) return
        val label = if (ifStmt.elseStatement != null) "if / else" else "if"
        out += errorRange(ifStmt, lines, ErrorHandlingKind.CONDITION, label)
    }

    /** Reports statements that map one-to-one onto a control-flow, resource, or concurrency construct. */
    private fun inspectConstruct(
        element: PsiElement,
        lines: LineMapper,
        out: MutableList<ErrorHandlingRange>,
    ) {
        val (kind, label) =
            when (element) {
                is GoExprSwitchStatement -> ErrorHandlingKind.SWITCH to "switch"
                is GoTypeSwitchStatement -> ErrorHandlingKind.SWITCH to "type switch"
                is GoForStatement -> ErrorHandlingKind.LOOP to "for"
                is GoReturnStatement -> ErrorHandlingKind.RETURN to "return"
                is GoBreakStatement -> ErrorHandlingKind.JUMP to "break"
                is GoContinueStatement -> ErrorHandlingKind.JUMP to "continue"
                is GoGotoStatement -> ErrorHandlingKind.JUMP to "goto"
                is GoFallthroughStatement -> ErrorHandlingKind.JUMP to "fallthrough"
                is GoDeferStatement -> ErrorHandlingKind.RESOURCE_SCOPE to "defer"
                is GoGoStatement -> ErrorHandlingKind.SPAWN_LOCK to "go"
                is GoSelectStatement -> ErrorHandlingKind.SPAWN_LOCK to "select"
                else -> return
            }
        out += errorRange(element, lines, kind, label)
    }

    private fun inspectIf(
        ifStmt: GoIfStatement,
        lines: LineMapper,
        out: MutableList<ErrorHandlingRange>,
        matchedConditionCalls: MutableSet<GoCallExpr>,
    ) {
        val condition = ifStmt.condition ?: return
        val initVarNames =
            ifStmt.statement
                ?.let { initStmt ->
                    PsiTreeUtil
                        .findChildrenOfType(initStmt, GoVarDefinition::class.java)
                        .mapNotNull { it.name }
                        .filter { isErrorVarName(it) }
                        .toSet()
                }.orEmpty()

        val nilCheckLabel = findNilCheckLabel(condition, initVarNames)
        if (nilCheckLabel != null) {
            out += errorRange(ifStmt, lines, ErrorHandlingKind.ERROR_CHECK, nilCheckLabel)
            return
        }

        val errorCalls =
            (
                listOfNotNull(condition as? GoCallExpr) +
                    PsiTreeUtil.findChildrenOfType(condition, GoCallExpr::class.java)
            ).filter { isErrorsIsOrAs(it) }
        if (errorCalls.isNotEmpty()) {
            matchedConditionCalls.addAll(errorCalls)
            out += errorRange(ifStmt, lines, ErrorHandlingKind.ERROR_CHECK, "if errors.Is/As")
        }
    }

    private fun findNilCheckLabel(
        condition: PsiElement,
        initVarNames: Set<String>,
    ): String? {
        val binaries =
            listOfNotNull(condition as? GoConditionalExpr) +
                PsiTreeUtil.findChildrenOfType(condition, GoConditionalExpr::class.java)
        for (expr in binaries) {
            val left = expr.left ?: continue
            val right = expr.right ?: continue
            val op =
                when {
                    expr.notEq != null -> "!="
                    expr.eq != null -> "=="
                    else -> continue
                }
            val other =
                when {
                    left.text == "nil" -> right
                    right.text == "nil" -> left
                    else -> continue
                }
            val refName =
                (other as? GoReferenceExpression)?.identifier?.text
                    ?: (other as? GoReferenceExpression)?.text
                    ?: continue
            if (isErrorVarName(refName) || refName in initVarNames) {
                return if (op == "!=") "if err != nil" else "if err == nil"
            }
        }
        return null
    }

    private fun inspectCall(
        call: GoCallExpr,
        lines: LineMapper,
        out: MutableList<ErrorHandlingRange>,
    ) {
        val callee = call.expression as? GoReferenceExpression ?: return
        val name = callee.identifier.text
        val qualifier = callee.qualifier?.text

        if (qualifier == null) {
            when (name) {
                "panic" -> out += errorRange(call, lines, ErrorHandlingKind.PANIC_RECOVER, "panic(...)")
                "recover" -> out += errorRange(call, lines, ErrorHandlingKind.PANIC_RECOVER, "recover()")
            }
            return
        }

        val qualifiedLabel = "$qualifier.$name"
        when {
            name in PANIC_METHODS -> {
                out += errorRange(call, lines, ErrorHandlingKind.PANIC_RECOVER, qualifiedLabel)
            }
            (qualifier == "errors" && name in ERRORS_PKG_FUNCS) || (qualifier == "fmt" && name == "Errorf") -> {
                out += errorRange(call, lines, ErrorHandlingKind.ERROR_CHECK, qualifiedLabel)
            }
        }
    }

    private fun isErrorsIsOrAs(call: GoCallExpr): Boolean {
        val callee = call.expression as? GoReferenceExpression ?: return false
        val name = callee.identifier.text
        return callee.qualifier?.text == "errors" && (name == "Is" || name == "As")
    }

    private fun isErrorVarName(name: String): Boolean = name == "err" || name == "e" || name.endsWith("Err") || name.endsWith("Error")

    companion object {
        private val PANIC_METHODS = setOf("Fatal", "Fatalf", "Fatalln", "Panic", "Panicf", "Panicln")
        private val ERRORS_PKG_FUNCS = setOf("New", "Join", "Unwrap", "Is", "As")
    }
}
