package dev.insight.review.constructs.kotlin

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructLanguageSupport
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.LineMapper
import dev.insight.review.constructs.constructRange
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
class KotlinConstructSupport : ConstructLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is KtFile

    override fun findConstructs(file: PsiFile): List<ConstructRange> {
        if (file !is KtFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ConstructRange>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    when (element) {
                        is KtTryExpression -> {
                            found += constructRange(element, lines, ConstructKind.TRY_CATCH, "try / catch")
                        }
                        is KtThrowExpression -> {
                            found += constructRange(element, lines, ConstructKind.THROW_RAISE, "throw")
                        }
                        is KtCallExpression -> inspectCall(element, lines, found)
                        is KtIfExpression -> {
                            if (!isElseIf(element)) {
                                val label = if (element.`else` != null) "if / else" else "if"
                                found += constructRange(element, lines, ConstructKind.CONDITION, label)
                            }
                        }
                        is KtWhenExpression -> {
                            found += constructRange(element, lines, ConstructKind.SWITCH, "when")
                        }
                        is KtForExpression -> {
                            found += constructRange(element, lines, ConstructKind.LOOP, "for")
                        }
                        is KtWhileExpression -> {
                            found += constructRange(element, lines, ConstructKind.LOOP, "while")
                        }
                        is KtDoWhileExpression -> {
                            found += constructRange(element, lines, ConstructKind.LOOP, "do-while")
                        }
                        is KtReturnExpression -> {
                            val label = element.getLabelName()?.let { "return@$it" } ?: "return"
                            found += constructRange(element, lines, ConstructKind.RETURN, label)
                        }
                        is KtBreakExpression -> {
                            found += constructRange(element, lines, ConstructKind.JUMP, "break")
                        }
                        is KtContinueExpression -> {
                            found += constructRange(element, lines, ConstructKind.JUMP, "continue")
                        }
                        is KtNamedFunction -> {
                            if (element.hasModifier(KtTokens.SUSPEND_KEYWORD)) {
                                found +=
                                    constructRange(
                                        element,
                                        lines,
                                        ConstructKind.ASYNC_AWAIT,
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
        out: MutableList<ConstructRange>,
    ) {
        val calleeName = (call.calleeExpression as? KtSimpleNameExpression)?.getReferencedName() ?: return
        val qualified = (call.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression === call }
        val receiverName = (qualified?.receiverExpression as? KtSimpleNameExpression)?.getReferencedName()

        when {
            calleeName == "runCatching" -> {
                out += constructRange(call, lines, ConstructKind.RESULT_OPTION, "runCatching")
            }
            qualified != null && calleeName in RESULT_METHODS -> {
                out += constructRange(call, lines, ConstructKind.RESULT_OPTION, ".$calleeName()")
            }
            receiverName == "Result" && calleeName == "failure" -> {
                val target = qualified ?: call
                out += constructRange(target, lines, ConstructKind.RESULT_OPTION, "Result.failure")
            }
            calleeName in ASSERTION_CALLS && qualified == null -> {
                out += constructRange(call, lines, ConstructKind.ASSERTION, "$calleeName(...)")
            }
            calleeName == "use" && qualified != null && call.hasLambdaArgument() -> {
                out += constructRange(qualified, lines, ConstructKind.RESOURCE_SCOPE, ".use { }")
            }
            calleeName in SPAWN_LOCK_CALLS && call.hasLambdaArgument() -> {
                out += constructRange(qualified ?: call, lines, ConstructKind.SPAWN_LOCK, "$calleeName { }")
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
