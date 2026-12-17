package dev.insight.review.constructs.javascript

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
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructLanguageSupport
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.LineMapper
import dev.insight.review.constructs.constructRange

/** Loaded only when the JavaScript plugin is present (see META-INF/dev.insight.workbench-call-graph-javascript.xml). */
class JavaScriptConstructSupport : ConstructLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is JSFile

    override fun findConstructs(file: PsiFile): List<ConstructRange> {
        if (file !is JSFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ConstructRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is JSTryStatement -> {
                            found += constructRange(element, lines, ConstructKind.TRY_CATCH, "try / catch")
                        }
                        is JSThrowStatement -> {
                            found += constructRange(element, lines, ConstructKind.THROW_RAISE, "throw")
                        }
                        is JSCallExpression -> inspectCall(element, lines, found)
                        is JSIfStatement ->
                            if (!isElseBranchOfIf(element)) {
                                val label = if (element.elseBranch != null) "if / else" else "if"
                                found += constructRange(element, lines, ConstructKind.CONDITION, label)
                            }
                        is JSConditionalExpression -> {
                            found += constructRange(element, lines, ConstructKind.CONDITION, "ternary")
                        }
                        is JSSwitchStatement -> {
                            found += constructRange(element, lines, ConstructKind.SWITCH, "switch")
                        }
                        is JSForStatement -> found += constructRange(element, lines, ConstructKind.LOOP, "for")
                        is JSForInStatement -> {
                            val isOf = element.node.findChildByType(JSTokenTypes.OF_KEYWORD) != null
                            found += constructRange(element, lines, ConstructKind.LOOP, if (isOf) "for-of" else "for-in")
                        }
                        is JSWhileStatement -> found += constructRange(element, lines, ConstructKind.LOOP, "while")
                        is JSDoWhileStatement -> found += constructRange(element, lines, ConstructKind.LOOP, "do-while")
                        is JSReturnStatement -> found += constructRange(element, lines, ConstructKind.RETURN, "return")
                        is JSBreakStatement -> found += constructRange(element, lines, ConstructKind.JUMP, "break")
                        is JSContinueStatement -> found += constructRange(element, lines, ConstructKind.JUMP, "continue")
                        is JSFunction ->
                            if (element.isAsync) {
                                found +=
                                    constructRange(
                                        element,
                                        lines,
                                        ConstructKind.ASYNC_AWAIT,
                                        "async function",
                                        signatureRange(element),
                                    )
                            }
                        is JSPrefixExpression ->
                            if (element.operationSign == JSTokenTypes.AWAIT_KEYWORD) {
                                found += constructRange(element, lines, ConstructKind.ASYNC_AWAIT, "await")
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
        out: MutableList<ConstructRange>,
    ) {
        val ref = call.methodExpression as? JSReferenceExpression ?: return
        val name = ref.referenceName ?: return
        val qualifier = ref.qualifier ?: return
        when {
            name == "catch" -> out += constructRange(call, lines, ConstructKind.RESULT_OPTION, ".catch()")
            name == "reject" && qualifier.text == "Promise" ->
                out += constructRange(call, lines, ConstructKind.THROW_RAISE, "Promise.reject()")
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
