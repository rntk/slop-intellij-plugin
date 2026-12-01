package dev.insight.review.errors.javascript

import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSFile
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSThrowStatement
import com.intellij.lang.javascript.psi.JSTryStatement
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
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
        file.accept(object : PsiRecursiveElementWalkingVisitor() {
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
                }
                super.visitElement(element)
            }
        })
        return found
    }

    private fun inspectCall(call: JSCallExpression, lines: LineMapper, out: MutableList<ErrorHandlingRange>) {
        val ref = call.methodExpression as? JSReferenceExpression ?: return
        val name = ref.referenceName ?: return
        val qualifier = ref.qualifier ?: return
        when {
            name == "catch" -> out += errorRange(call, lines, ErrorHandlingKind.RESULT_OPTION, ".catch()")
            name == "reject" && qualifier.text == "Promise" ->
                out += errorRange(call, lines, ErrorHandlingKind.THROW_RAISE, "Promise.reject()")
        }
    }
}
