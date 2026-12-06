package dev.insight.review.errors.kotlin

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.LineMapper
import dev.insight.review.errors.errorRange
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBreakExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtContainerNodeForControlStructureBody
import org.jetbrains.kotlin.psi.KtContinueExpression
import org.jetbrains.kotlin.psi.KtDoWhileExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.KtWhileExpression

/** Loaded only when the Kotlin plugin is present (see META-INF/dev.insight.workbench-call-graph-kotlin.xml). */
class KotlinErrorHandlingSupport : ErrorHandlingLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is KtFile

    override fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange> {
        if (file !is KtFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ErrorHandlingRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is KtTryExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.TRY_CATCH, "try / catch")
                        }
                        is KtThrowExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.THROW_RAISE, "throw")
                        }
                        is KtCallExpression -> inspectCall(element, lines, found)
                        is KtIfExpression -> {
                            if (!isElseIf(element)) {
                                val label = if (element.`else` != null) "if / else" else "if"
                                found += errorRange(element, lines, ErrorHandlingKind.CONDITION, label)
                            }
                        }
                        is KtWhenExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.SWITCH, "when")
                        }
                        is KtForExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, "for")
                        }
                        is KtWhileExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, "while")
                        }
                        is KtDoWhileExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.LOOP, "do-while")
                        }
                        is KtReturnExpression -> {
                            val label = element.getLabelName()?.let { "return@$it" } ?: "return"
                            found += errorRange(element, lines, ErrorHandlingKind.RETURN, label)
                        }
                        is KtBreakExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.JUMP, "break")
                        }
                        is KtContinueExpression -> {
                            found += errorRange(element, lines, ErrorHandlingKind.JUMP, "continue")
                        }
                        is KtNamedFunction -> {
                            if (element.hasModifier(KtTokens.SUSPEND_KEYWORD)) {
                                found +=
                                    errorRange(
                                        element,
                                        lines,
                                        ErrorHandlingKind.ASYNC_AWAIT,
                                        "suspend fun",
                                        signatureRange(element),
                                    )
                            }
                        }
                    }
                    super.visitElement(element)
                }
            },
        )
        return found
    }

    private fun inspectCall(
        call: KtCallExpression,
        lines: LineMapper,
        out: MutableList<ErrorHandlingRange>,
    ) {
        val calleeName = (call.calleeExpression as? KtSimpleNameExpression)?.getReferencedName() ?: return
        val qualified = (call.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression === call }
        val receiverName = (qualified?.receiverExpression as? KtSimpleNameExpression)?.getReferencedName()

        when {
            calleeName == "runCatching" -> {
                out += errorRange(call, lines, ErrorHandlingKind.RESULT_OPTION, "runCatching")
            }
            qualified != null && calleeName in RESULT_METHODS -> {
                out += errorRange(call, lines, ErrorHandlingKind.RESULT_OPTION, ".$calleeName()")
            }
            receiverName == "Result" && calleeName == "failure" -> {
                val target = qualified ?: call
                out += errorRange(target, lines, ErrorHandlingKind.RESULT_OPTION, "Result.failure")
            }
            calleeName in ASSERTION_CALLS && qualified == null -> {
                out += errorRange(call, lines, ErrorHandlingKind.ASSERTION, "$calleeName(...)")
            }
            calleeName == "use" && qualified != null && call.hasLambdaArgument() -> {
                out += errorRange(qualified, lines, ErrorHandlingKind.RESOURCE_SCOPE, ".use { }")
            }
            calleeName in SPAWN_LOCK_CALLS && call.hasLambdaArgument() -> {
                out += errorRange(qualified ?: call, lines, ErrorHandlingKind.SPAWN_LOCK, "$calleeName { }")
            }
        }
    }

    private fun KtCallExpression.hasLambdaArgument(): Boolean =
        lambdaArguments.isNotEmpty() || valueArguments.any { it.getArgumentExpression() is KtLambdaExpression }

    private fun isElseIf(expression: KtIfExpression): Boolean {
        val container = expression.parent as? KtContainerNodeForControlStructureBody ?: return false
        return (container.parent as? KtIfExpression)?.`else` === expression
    }

    /** Declaration start (after any doc comment) up to the end of the signature, excluding the body. */
    private fun signatureRange(function: KtNamedFunction): TextRange {
        val start = function.modifierList?.textRange?.startOffset ?: function.textRange.startOffset
        val body = function.bodyExpression ?: return TextRange(start, function.textRange.endOffset)
        val end = PsiTreeUtil.skipWhitespacesBackward(body)?.textRange?.endOffset ?: body.textRange.startOffset
        return TextRange(start, maxOf(start, end))
    }

    companion object {
        private val RESULT_METHODS =
            setOf(
                "onFailure",
                "recover",
                "recoverCatching",
                "getOrElse",
                "getOrThrow",
                "getOrNull",
                "exceptionOrNull",
            )
        private val SPAWN_LOCK_CALLS =
            setOf(
                "synchronized",
                "launch",
                "async",
                "runBlocking",
                "withContext",
                "thread",
            )
        private val ASSERTION_CALLS =
            setOf(
                "error",
                "check",
                "require",
                "checkNotNull",
                "requireNotNull",
            )
    }
}
