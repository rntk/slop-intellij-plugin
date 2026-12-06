package dev.insight.review.errors.java

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiAssertStatement
import com.intellij.psi.PsiBreakStatement
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiContinueStatement
import com.intellij.psi.PsiDoWhileStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiForeachStatement
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiSwitchBlock
import com.intellij.psi.PsiSynchronizedStatement
import com.intellij.psi.PsiThrowStatement
import com.intellij.psi.PsiTryStatement
import com.intellij.psi.PsiWhileStatement
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.LineMapper
import dev.insight.review.errors.errorRange

/** Loaded only when the Java plugin is present (see META-INF/dev.insight.workbench-call-graph-java.xml). */
class JavaErrorHandlingSupport : ErrorHandlingLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is PsiJavaFile

    override fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange> {
        if (file !is PsiJavaFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ErrorHandlingRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is PsiTryStatement -> {
                            val label = if (element.resourceList != null) "try-with-resources" else "try / catch"
                            found += errorRange(element, lines, ErrorHandlingKind.TRY_CATCH, label)
                            if (element.resourceList != null) {
                                found += errorRange(element, lines, ErrorHandlingKind.RESOURCE_SCOPE, "try-with-resources")
                            }
                        }
                        is PsiThrowStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.THROW_RAISE, "throw")
                        }
                        is PsiAssertStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.ASSERTION, "assert")
                        }
                        is PsiMethod -> {
                            val throwsList = element.throwsList
                            if (throwsList.referencedTypes.isNotEmpty()) {
                                found += errorRange(throwsList, lines, ErrorHandlingKind.THROW_RAISE, "throws")
                            }
                            if (element.hasModifierProperty(PsiModifier.SYNCHRONIZED)) {
                                found +=
                                    errorRange(
                                        element,
                                        lines,
                                        ErrorHandlingKind.SPAWN_LOCK,
                                        "synchronized method",
                                        signatureRange(element),
                                    )
                            }
                        }
                        is PsiIfStatement -> {
                            if (!isElseIf(element)) {
                                val label = if (element.elseBranch != null) "if / else" else "if"
                                found += errorRange(element, lines, ErrorHandlingKind.CONDITION, label)
                            }
                        }
                        is PsiConditionalExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.CONDITION, "ternary")
                        }
                        is PsiSwitchBlock -> {
                            found += errorRange(element, lines, ErrorHandlingKind.SWITCH, "switch")
                        }
                        is PsiForStatement, is PsiForeachStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, "for")
                        }
                        is PsiWhileStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, "while")
                        }
                        is PsiDoWhileStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, "do-while")
                        }
                        is PsiReturnStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.RETURN, "return")
                        }
                        is PsiBreakStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.JUMP, "break")
                        }
                        is PsiContinueStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.JUMP, "continue")
                        }
                        is PsiSynchronizedStatement -> {
                            found += errorRange(element, lines, ErrorHandlingKind.SPAWN_LOCK, "synchronized")
                        }
                    }
                    super.visitElement(element)
                }
            },
        )
        return found
    }

    private fun isElseIf(statement: PsiIfStatement): Boolean = (statement.parent as? PsiIfStatement)?.elseBranch === statement

    /** Declaration start (after any doc comment) up to the end of the signature, excluding the body. */
    private fun signatureRange(method: PsiMethod): TextRange {
        val start = method.modifierList.textRange.startOffset
        val body = method.body ?: return TextRange(start, method.textRange.endOffset)
        val end = PsiTreeUtil.skipWhitespacesBackward(body)?.textRange?.endOffset ?: body.textRange.startOffset
        return TextRange(start, maxOf(start, end))
    }
}
