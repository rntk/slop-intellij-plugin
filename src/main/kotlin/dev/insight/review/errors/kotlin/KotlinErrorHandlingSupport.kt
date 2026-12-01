package dev.insight.review.errors.kotlin

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.LineMapper
import dev.insight.review.errors.errorRange
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtTryExpression

/** Loaded only when the Kotlin plugin is present (see META-INF/dev.insight.workbench-call-graph-kotlin.xml). */
class KotlinErrorHandlingSupport : ErrorHandlingLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is KtFile

    override fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange> {
        if (file !is KtFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ErrorHandlingRange>()
        file.accept(object : PsiRecursiveElementWalkingVisitor() {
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
                }
                super.visitElement(element)
            }
        })
        return found
    }

    private fun inspectCall(call: KtCallExpression, lines: LineMapper, out: MutableList<ErrorHandlingRange>) {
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
        }
    }

    companion object {
        private val RESULT_METHODS = setOf(
            "onFailure",
            "recover",
            "recoverCatching",
            "getOrElse",
            "getOrThrow",
            "getOrNull",
            "exceptionOrNull",
        )
        private val ASSERTION_CALLS = setOf(
            "error",
            "check",
            "require",
            "checkNotNull",
            "requireNotNull",
        )
    }
}
