package dev.insight.review.constructs.java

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
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructLanguageSupport
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.LineMapper
import dev.insight.review.constructs.constructRange

/** Loaded only when the Java plugin is present (see META-INF/dev.insight.workbench-call-graph-java.xml). */
class JavaConstructSupport : ConstructLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is PsiJavaFile

    override fun findConstructs(file: PsiFile): List<ConstructRange> {
        if (file !is PsiJavaFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ConstructRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is PsiTryStatement -> {
                            val label = if (element.resourceList != null) "try-with-resources" else "try / catch"
                            found += constructRange(element, lines, ConstructKind.TRY_CATCH, label)
                            if (element.resourceList != null) {
                                found += constructRange(element, lines, ConstructKind.RESOURCE_SCOPE, "try-with-resources")
                            }
                        }
                        is PsiThrowStatement -> {
                            found += constructRange(element, lines, ConstructKind.THROW_RAISE, "throw")
                        }
                        is PsiAssertStatement -> {
                            found += constructRange(element, lines, ConstructKind.ASSERTION, "assert")
                        }
                        is PsiMethod -> {
                            val throwsList = element.throwsList
                            if (throwsList.referencedTypes.isNotEmpty()) {
                                found += constructRange(throwsList, lines, ConstructKind.THROW_RAISE, "throws")
                            }
                            if (element.hasModifierProperty(PsiModifier.SYNCHRONIZED)) {
                                found +=
                                    constructRange(
                                        element,
                                        lines,
                                        ConstructKind.SPAWN_LOCK,
                                        "synchronized method",
                                        signatureRange(element),
                                    )
                            }
                        }
                        is PsiIfStatement -> {
                            if (!isElseIf(element)) {
                                val label = if (element.elseBranch != null) "if / else" else "if"
                                found += constructRange(element, lines, ConstructKind.CONDITION, label)
                            }
                        }
                        is PsiConditionalExpression -> {
                            found += constructRange(element, lines, ConstructKind.CONDITION, "ternary")
                        }
                        is PsiSwitchBlock -> {
                            found += constructRange(element, lines, ConstructKind.SWITCH, "switch")
                        }
                        is PsiForStatement, is PsiForeachStatement -> {
                            found += constructRange(element, lines, ConstructKind.LOOP, "for")
                        }
                        is PsiWhileStatement -> {
                            found += constructRange(element, lines, ConstructKind.LOOP, "while")
                        }
                        is PsiDoWhileStatement -> {
                            found += constructRange(element, lines, ConstructKind.LOOP, "do-while")
                        }
                        is PsiReturnStatement -> {
                            found += constructRange(element, lines, ConstructKind.RETURN, "return")
                        }
                        is PsiBreakStatement -> {
                            found += constructRange(element, lines, ConstructKind.JUMP, "break")
                        }
                        is PsiContinueStatement -> {
                            found += constructRange(element, lines, ConstructKind.JUMP, "continue")
                        }
                        is PsiSynchronizedStatement -> {
                            found += constructRange(element, lines, ConstructKind.SPAWN_LOCK, "synchronized")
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
