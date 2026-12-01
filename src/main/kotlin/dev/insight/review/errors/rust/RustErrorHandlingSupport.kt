package dev.insight.review.errors.rust

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingLanguageSupport
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.LineMapper
import dev.insight.review.errors.errorRange
import org.rust.lang.core.psi.RsCallExpr
import org.rust.lang.core.psi.RsFile
import org.rust.lang.core.psi.RsIfExpr
import org.rust.lang.core.psi.RsLetDecl
import org.rust.lang.core.psi.RsLetExpr
import org.rust.lang.core.psi.RsMacroCall
import org.rust.lang.core.psi.RsMatchExpr
import org.rust.lang.core.psi.RsMethodCall
import org.rust.lang.core.psi.RsPathExpr
import org.rust.lang.core.psi.RsTryExpr

/** Loaded only with the JetBrains Rust plugin (see META-INF/dev.insight.workbench-call-graph-rust.xml). */
class RustErrorHandlingSupport : ErrorHandlingLanguageSupport {
    override fun supportsFile(file: PsiFile): Boolean = file is RsFile

    override fun findErrorHandling(file: PsiFile): List<ErrorHandlingRange> {
        if (file !is RsFile) return emptyList()
        val lines = LineMapper(file.text)
        val found = mutableListOf<ErrorHandlingRange>()
        file.accept(object : PsiRecursiveElementWalkingVisitor() {
            override fun visitElement(element: PsiElement) {
                ProgressManager.checkCanceled()
                when (element) {
                    is RsTryExpr -> {
                        found += errorRange(element, lines, ErrorHandlingKind.RESULT_OPTION, "? operator")
                    }
                    is RsMacroCall -> inspectMacro(element, lines, found)
                    is RsMethodCall -> inspectMethodCall(element, lines, found)
                    is RsCallExpr -> inspectCall(element, lines, found)
                    is RsMatchExpr -> inspectMatch(element, lines, found)
                    is RsIfExpr -> inspectIf(element, lines, found)
                    is RsLetDecl -> {
                        if (element.letElseBranch != null) {
                            found += errorRange(element, lines, ErrorHandlingKind.RESULT_OPTION, "let ... else")
                        }
                    }
                }
                super.visitElement(element)
            }
        })
        return found
    }

    private fun inspectMacro(macro: RsMacroCall, lines: LineMapper, out: MutableList<ErrorHandlingRange>) {
        val name = macro.path.referenceName ?: return
        when (name) {
            in PANIC_MACROS -> out += errorRange(macro, lines, ErrorHandlingKind.PANIC_RECOVER, "$name!")
            in ASSERT_MACROS -> out += errorRange(macro, lines, ErrorHandlingKind.ASSERTION, "$name!")
            in RESULT_MACROS -> out += errorRange(macro, lines, ErrorHandlingKind.RESULT_OPTION, "$name!")
        }
    }

    private fun inspectMethodCall(call: RsMethodCall, lines: LineMapper, out: MutableList<ErrorHandlingRange>) {
        val name = call.referenceName
        if (name in RESULT_METHODS) {
            out += errorRange(call, lines, ErrorHandlingKind.RESULT_OPTION, ".$name()")
        }
    }

    private fun inspectCall(call: RsCallExpr, lines: LineMapper, out: MutableList<ErrorHandlingRange>) {
        val pathText = (call.expr as? RsPathExpr)?.path?.text ?: return
        when (pathText) {
            "Err", "Result::Err" -> out += errorRange(call, lines, ErrorHandlingKind.RESULT_OPTION, "Err(...)")
            "catch_unwind", "panic::catch_unwind", "std::panic::catch_unwind" ->
                out += errorRange(call, lines, ErrorHandlingKind.PANIC_RECOVER, "catch_unwind")
        }
    }

    private fun inspectMatch(matchExpr: RsMatchExpr, lines: LineMapper, out: MutableList<ErrorHandlingRange>) {
        val arms = matchExpr.matchBody?.matchArmList ?: return
        if (arms.any { arm -> isResultOrOptionPattern(arm.pat.text) }) {
            out += errorRange(matchExpr, lines, ErrorHandlingKind.RESULT_OPTION, "match Result/Option")
        }
    }

    private fun inspectIf(ifExpr: RsIfExpr, lines: LineMapper, out: MutableList<ErrorHandlingRange>) {
        val cond = ifExpr.condition ?: return
        val letExpr = PsiTreeUtil.findChildOfType(cond, RsLetExpr::class.java, false) ?: return
        val patText = letExpr.pat?.text ?: return
        if (isResultOrOptionPattern(patText)) {
            out += errorRange(ifExpr, lines, ErrorHandlingKind.RESULT_OPTION, "if let Result/Option")
        }
    }

    private fun isResultOrOptionPattern(text: String): Boolean =
        RESULT_OPTION_PATTERN.containsMatchIn(text)

    companion object {
        private val RESULT_OPTION_PATTERN = Regex("""\b(Ok|Err|Some)\s*\(|\bNone\b""")
        private val PANIC_MACROS = setOf("panic", "unreachable", "unimplemented", "todo")
        private val ASSERT_MACROS = setOf("assert", "assert_eq", "assert_ne", "debug_assert", "debug_assert_eq", "debug_assert_ne")
        private val RESULT_MACROS = setOf("bail", "ensure", "anyhow")
        private val RESULT_METHODS = setOf(
            "unwrap",
            "expect",
            "unwrap_err",
            "expect_err",
            "unwrap_or",
            "unwrap_or_else",
            "unwrap_or_default",
            "ok",
            "err",
            "ok_or",
            "ok_or_else",
            "map_err",
            "and_then",
            "or_else",
            "is_err",
            "is_ok",
            "is_none",
            "is_some",
            "transpose",
            "context",
            "with_context",
        )
    }
}
