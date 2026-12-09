package dev.insight.review.errors.python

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
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.LineMapper
import dev.insight.review.errors.commentSummary
import dev.insight.review.errors.errorRange

/** Loaded only when the Python plugin is present (see META-INF/dev.insight.workbench-call-graph-python.xml). */
class PythonErrorHandlingSupport : ErrorHandlingLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is PyFile

    override fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange> {
        if (file !is PyFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ErrorHandlingRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is PyTryExceptStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.TRY_CATCH, "try / except")
                        }
                        is PyRaiseStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.THROW_RAISE, "raise")
                        }
                        is PyAssertStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.ASSERTION, "assert")
                        }
                        is PyIfStatement -> {
                            val hasElse = element.elsePart != null || element.elifParts.isNotEmpty()
                            val label = if (hasElse) "if / else" else "if"
                            found += errorRange(element, lines, ErrorHandlingKind.CONDITION, label)
                        }
                        is PyConditionalExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.CONDITION, "ternary")
                        }
                        is PyMatchStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.SWITCH, "match")
                        }
                        is PyForStatement -> {
                            val label = if (element.isAsync) "async for" else "for"
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, label)
                        }
                        is PyWhileStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, "while")
                        }
                        is PyReturnStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.RETURN, "return")
                        }
                        is PyBreakStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.JUMP, "break")
                        }
                        is PyContinueStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.JUMP, "continue")
                        }
                        is PyWithStatement -> {
                            val label = if (element.isAsync) "async with" else "with"
                            found += errorRange(element, lines, ErrorHandlingKind.RESOURCE_SCOPE, label)
                        }
                        is PyFunction ->
                            if (element.isAsync) {
                                found +=
                                    errorRange(
                                        element,
                                        lines,
                                        ErrorHandlingKind.ASYNC_AWAIT,
                                        "async def",
                                        signatureRange(element),
                                    )
                            }
                        is PyPrefixExpression ->
                            if (element.operator == PyTokenTypes.AWAIT_KEYWORD) {
                                found += errorRange(element, lines, ErrorHandlingKind.ASYNC_AWAIT, "await")
                            }
                    }
                    if (element is PyDocStringOwner) {
                        element.docStringExpression?.let { doc ->
                            val (startLine, endLine) = lines.rangeLines(doc.textRange)
                            found +=
                                ErrorHandlingRange(
                                    startLine = startLine,
                                    endLine = endLine,
                                    kind = ErrorHandlingKind.DOC_COMMENT,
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
