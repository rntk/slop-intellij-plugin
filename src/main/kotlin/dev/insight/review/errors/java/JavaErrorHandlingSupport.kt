package dev.insight.review.errors.java

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiAssertStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiThrowStatement
import com.intellij.psi.PsiTryStatement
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
        file.accept(object : PsiRecursiveElementWalkingVisitor() {
            override fun visitElement(element: PsiElement) {
                ProgressManager.checkCanceled()
                when (element) {
                    is PsiTryStatement -> {
                        val label = if (element.resourceList != null) "try-with-resources" else "try / catch"
                        found += errorRange(element, lines, ErrorHandlingKind.TRY_CATCH, label)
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
                    }
                }
                super.visitElement(element)
            }
        })
        return found
    }
}
