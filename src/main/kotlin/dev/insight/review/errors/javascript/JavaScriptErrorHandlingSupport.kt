package dev.insight.review.errors.javascript

import com.intellij.lang.javascript.JSTokenTypes
import com.intellij.lang.javascript.psi.JSBreakStatement
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSConditionalExpression
import com.intellij.lang.javascript.psi.JSContinueStatement
import com.intellij.lang.javascript.psi.JSDoWhileStatement
import com.intellij.lang.javascript.psi.JSFile
import com.intellij.lang.javascript.psi.JSForInStatement
import com.intellij.lang.javascript.psi.JSForStatement
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSIfStatement
import com.intellij.lang.javascript.psi.JSPrefixExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSReturnStatement
import com.intellij.lang.javascript.psi.JSSwitchStatement
import com.intellij.lang.javascript.psi.JSThrowStatement
import com.intellij.lang.javascript.psi.JSTryStatement
import com.intellij.lang.javascript.psi.JSWhileStatement
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.LineMapper
import dev.insight.review.errors.errorRange

/** Loaded only when the JavaScript plugin is present (see META-INF/dev.insight.workbench-call-graph-javascript.xml). */
class JavaScriptErrorHandlingSupport : ErrorHandlingLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is JSFile

    override fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange> {
        if (file !is JSFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ErrorHandlingRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is JSTryStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.TRY_CATCH, "try / catch")
                        }
                        is JSThrowStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.THROW_RAISE, "throw")
                        }
                        is JSCallExpression -> inspectCall(element, lines, found)
                        is JSIfStatement ->
                            if (!isElseBranchOfIf(element)) {
                                val label = if (element.elseBranch != null) "if / else" else "if"
                                found += errorRange(element, lines, ErrorHandlingKind.CONDITION, label)
                            }
                        is JSConditionalExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.CONDITION, "ternary")
                        }
                        is JSSwitchStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.SWITCH, "switch")
                        }
                        is JSForStatement -> found += errorRange(element, lines, ErrorHandlingKind.LOOP, "for")
                        is JSForInStatement -> {
                            val isOf = element.node.findChildByType(JSTokenTypes.OF_KEYWORD) != null
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, if (isOf) "for-of" else "for-in")
                        }
                        is JSWhileStatement -> found += errorRange(element, lines, ErrorHandlingKind.LOOP, "while")
                        is JSDoWhileStatement -> found += errorRange(element, lines, ErrorHandlingKind.LOOP, "do-while")
                        is JSReturnStatement -> found += errorRange(element, lines, ErrorHandlingKind.RETURN, "return")
                        is JSBreakStatement -> found += errorRange(element, lines, ErrorHandlingKind.JUMP, "break")
                        is JSContinueStatement -> found += errorRange(element, lines, ErrorHandlingKind.JUMP, "continue")
                        is JSFunction ->
                            if (element.isAsync) {
                                found +=
                                    errorRange(
                                        element,
                                        lines,
                                        ErrorHandlingKind.ASYNC_AWAIT,
                                        "async function",
                                        signatureRange(element),
                                    )
                            }
                        is JSPrefixExpression ->
                            if (element.operationSign == JSTokenTypes.AWAIT_KEYWORD) {
                                found += errorRange(element, lines, ErrorHandlingKind.ASYNC_AWAIT, "await")
                            }
                    }
                    super.visitElement(element)
                }
            },
        )
        return found
    }

    private fun inspectCall(
        call: JSCallExpression,
        lines: LineMapper,
        out: MutableList<ErrorHandlingRange>,
    ) {
        val ref = call.methodExpression as? JSReferenceExpression ?: return
        val name = ref.referenceName ?: return
        val qualifier = ref.qualifier ?: return
        when {
            name == "catch" -> out += errorRange(call, lines, ErrorHandlingKind.RESULT_OPTION, ".catch()")
            name == "reject" && qualifier.text == "Promise" ->
                out += errorRange(call, lines, ErrorHandlingKind.THROW_RAISE, "Promise.reject()")
        }
    }

    /** True for the `if` of an `else if`; the outermost `if` already covers the whole chain. */
    private fun isElseBranchOfIf(statement: JSIfStatement): Boolean = (statement.parent as? JSIfStatement)?.elseBranch === statement

    /** Function start up to its body: the block, or the expression body of an arrow function. */
    private fun signatureRange(function: JSFunction): TextRange {
        val start = function.textRange.startOffset
        val body = function.block ?: function.lastChild?.takeUnless { it is PsiWhiteSpace }
        val end =
            body?.let { PsiTreeUtil.skipWhitespacesBackward(it)?.textRange?.endOffset }
                ?: return function.textRange
        return if (end > start) TextRange(start, end) else function.textRange
    }
}
