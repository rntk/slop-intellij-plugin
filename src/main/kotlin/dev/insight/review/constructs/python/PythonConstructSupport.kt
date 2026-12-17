package dev.insight.review.constructs.python

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.python.PyTokenTypes
import com.jetbrains.python.psi.PyAssertStatement
import com.jetbrains.python.psi.PyBreakStatement
import com.jetbrains.python.psi.PyConditionalExpression
import com.jetbrains.python.psi.PyContinueStatement
import com.jetbrains.python.psi.PyDocStringOwner
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.PyForStatement
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyIfStatement
import com.jetbrains.python.psi.PyMatchStatement
import com.jetbrains.python.psi.PyPrefixExpression
import com.jetbrains.python.psi.PyRaiseStatement
import com.jetbrains.python.psi.PyReturnStatement
import com.jetbrains.python.psi.PyTryExceptStatement
import com.jetbrains.python.psi.PyWhileStatement
import com.jetbrains.python.psi.PyWithStatement
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructLanguageSupport
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.LineMapper
import dev.insight.review.constructs.commentSummary
import dev.insight.review.constructs.constructRange

/** Loaded only when the Python plugin is present (see META-INF/dev.insight.workbench-call-graph-python.xml). */
class PythonConstructSupport : ConstructLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is PyFile

    override fun findConstructs(file: PsiFile): List<ConstructRange> {
        if (file !is PyFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ConstructRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is PyTryExceptStatement -> {
                            found += constructRange(element, lines, ConstructKind.TRY_CATCH, "try / except")
                        }
                        is PyRaiseStatement -> {
                            found += constructRange(element, lines, ConstructKind.THROW_RAISE, "raise")
                        }
                        is PyAssertStatement -> {
                            found += constructRange(element, lines, ConstructKind.ASSERTION, "assert")
                        }
                        is PyIfStatement -> {
                            val hasElse = element.elsePart != null || element.elifParts.isNotEmpty()
                            val label = if (hasElse) "if / else" else "if"
                            found += constructRange(element, lines, ConstructKind.CONDITION, label)
                        }
                        is PyConditionalExpression -> {
                            found += constructRange(element, lines, ConstructKind.CONDITION, "ternary")
                        }
                        is PyMatchStatement -> {
                            found += constructRange(element, lines, ConstructKind.SWITCH, "match")
                        }
                        is PyForStatement -> {
                            val label = if (element.isAsync) "async for" else "for"
                            found += constructRange(element, lines, ConstructKind.LOOP, label)
                        }
                        is PyWhileStatement -> {
                            found += constructRange(element, lines, ConstructKind.LOOP, "while")
                        }
                        is PyReturnStatement -> {
                            found += constructRange(element, lines, ConstructKind.RETURN, "return")
                        }
                        is PyBreakStatement -> {
                            found += constructRange(element, lines, ConstructKind.JUMP, "break")
                        }
                        is PyContinueStatement -> {
                            found += constructRange(element, lines, ConstructKind.JUMP, "continue")
                        }
                        is PyWithStatement -> {
                            val label = if (element.isAsync) "async with" else "with"
                            found += constructRange(element, lines, ConstructKind.RESOURCE_SCOPE, label)
                        }
                        is PyFunction ->
                            if (element.isAsync) {
                                found +=
                                    constructRange(
                                        element,
                                        lines,
                                        ConstructKind.ASYNC_AWAIT,
                                        "async def",
                                        signatureRange(element),
                                    )
                            }
                        is PyPrefixExpression ->
                            if (element.operator == PyTokenTypes.AWAIT_KEYWORD) {
                                found += constructRange(element, lines, ConstructKind.ASYNC_AWAIT, "await")
                            }
                    }
                    if (element is PyDocStringOwner) {
                        element.docStringExpression?.let { doc ->
                            val (startLine, endLine) = lines.rangeLines(doc.textRange)
                            found +=
                                ConstructRange(
                                    startLine = startLine,
                                    endLine = endLine,
                                    kind = ConstructKind.DOC_COMMENT,
                                    label = "docstring",
                                    summary = commentSummary(doc.text),
                                )
                        }
                    }
                    super.visitElement(element)
                }
            },
        )
        return found
    }

    /** Declaration start up to the end of the header (the colon), excluding the body statement list. */
    private fun signatureRange(function: PyFunction): TextRange {
        val start = function.textRange.startOffset
        val end = PsiTreeUtil.skipWhitespacesBackward(function.statementList)?.textRange?.endOffset ?: start
        return if (end > start) TextRange(start, end) else function.textRange
    }
}
