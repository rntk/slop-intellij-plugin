package dev.insight.review.errors.python

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.jetbrains.python.psi.PyAssertStatement
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.PyRaiseStatement
import com.jetbrains.python.psi.PyTryExceptStatement
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.LineMapper
import dev.insight.review.errors.errorRange

/** Loaded only when the Python plugin is present (see META-INF/dev.insight.workbench-call-graph-python.xml). */
class PythonErrorHandlingSupport : ErrorHandlingLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is PyFile

    override fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange> {
        if (file !is PyFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ErrorHandlingRange>()
        file.accept(object : PsiRecursiveElementWalkingVisitor() {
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
                }
                super.visitElement(element)
            }
        })
        return found
    }
}
