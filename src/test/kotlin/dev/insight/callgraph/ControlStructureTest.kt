package dev.insight.callgraph

import dev.insight.callgraph.ControlNode.BLOCK
import dev.insight.callgraph.ControlNode.CASE
import dev.insight.callgraph.ControlNode.CONDITIONAL
import dev.insight.callgraph.ControlNode.ELSE_PART
import dev.insight.callgraph.ControlNode.HANDLER
import dev.insight.callgraph.ControlNode.IF
import dev.insight.callgraph.ControlNode.IF_PART
import dev.insight.callgraph.ControlNode.LABEL
import dev.insight.callgraph.ControlNode.LAMBDA
import dev.insight.callgraph.ControlNode.LOOP
import dev.insight.callgraph.ControlNode.OTHER
import dev.insight.callgraph.ControlNode.RAISE
import dev.insight.callgraph.ControlNode.RETURN
import dev.insight.callgraph.ControlNode.SWITCH
import dev.insight.callgraph.ControlNode.THROW
import dev.insight.callgraph.ControlNode.TRY
import dev.insight.graph.ControlFrame
import dev.insight.graph.ControlKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlStructureTest {
    private fun infer(
        cls: String,
        text: String = "",
    ) = inferControlNode(classWords(cls)) { text }

    @Test fun `class names split into camel case words without the Impl suffix`() {
        assertEquals(setOf("Psi", "If", "Statement"), classWords("PsiIfStatementImpl"))
        assertEquals(setOf("Kt", "When", "Entry"), classWords("KtWhenEntry"))
        assertEquals(setOf("Py", "If", "Part"), classWords("PyIfPart"))
        assertEquals(setOf("XML", "Tag"), classWords("XMLTag"))
        assertEquals(setOf("Leaf"), classWords("Leaf"))
    }

    @Test fun `roles are inferred from class name words`() {
        assertEquals(IF, infer("PsiIfStatementImpl"))
        assertEquals(IF_PART, infer("PyIfPart"))
        assertEquals(ELSE_PART, infer("PyElsePart"))
        assertEquals(HANDLER, infer("PsiCatchSection"))
        assertEquals(HANDLER, infer("PyExceptPart"))
        assertEquals(OTHER, infer("PyExcept"))
        assertEquals(CASE, infer("KtWhenEntry"))
        assertEquals(SWITCH, infer("PsiSwitchStatement"))
        assertEquals(SWITCH, infer("KtWhenExpression"))
        assertEquals(LABEL, infer("PsiSwitchLabelStatement"))
        assertEquals(LABEL, infer("PsiLabeledStatement"))
        assertEquals(BLOCK, infer("PsiCodeBlock"))
        assertEquals(BLOCK, infer("KtBlockExpression"))
        assertEquals(CONDITIONAL, infer("PsiConditionalExpression"))
        assertEquals(TRY, infer("PsiTryStatement"))
        assertEquals(LOOP, infer("PsiForeachStatement"))
        assertEquals(LOOP, infer("KtWhileExpression"))
        assertEquals(LAMBDA, infer("PsiLambdaExpression"))
        assertEquals(LAMBDA, infer("KtFunctionLiteral"))
        assertEquals(OTHER, infer("PsiMethodCallExpression"))
        // Parts of a lambda are not lambdas.
        assertEquals(BLOCK, infer("KtFunctionLiteralBody"))
    }

    @Test fun `exits are told apart by the source keyword and labeled returns are not exits`() {
        assertEquals(RETURN, infer("PsiReturnStatement", "return 1;"))
        assertEquals(RETURN, infer("KtReturnExpression", "  return"))
        assertEquals(OTHER, infer("KtReturnExpression", "return@forEach"))
        assertEquals(THROW, infer("PsiThrowStatement", "throw new X();"))
        assertEquals(RAISE, infer("PyRaiseStatement", "raise ValueError"))
        assertEquals(OTHER, infer("PyReturnStatement", "yield 1"))
    }

    @Test fun `source text is read only for exits`() {
        var read = false
        inferControlNode(classWords("PsiIfStatement")) {
            read = true
            ""
        }
        assertFalse(read)
        inferControlNode(classWords("PsiReturnStatement")) {
            read = true
            "return"
        }
        assertTrue(read)
    }

    @Test fun `exit keywords`() {
        assertEquals("return", exitKeyword(RETURN))
        assertEquals("throw", exitKeyword(THROW))
        assertEquals("raise", exitKeyword(RAISE))
        assertNull(exitKeyword(IF))
        assertNull(exitKeyword(OTHER))
    }

    @Test fun `loop frame appears once the call is past the header`() {
        val text = "for (int i = 0; i < n; i++) { work(); }"
        assertNull(loopFrame(text, 10, 12))
        assertEquals(ControlFrame(ControlKind.LOOP, 10, 10, "for (int i = 0; i < n; i++)"), loopFrame(text, 10, 10 + text.indexOf("work")))
    }

    @Test fun `do while loops are labeled by their condition`() {
        val text = "do { work(); } while (more());"
        val frame = loopFrame(text, 0, text.indexOf("work"))!!
        assertEquals("repeat while (more());", frame.label)
        assertEquals(ControlKind.LOOP, frame.kind)
        assertEquals(0, frame.construct)
        assertEquals(0, frame.branch)
    }

    @Test fun `handler frame is labeled by the caught exception`() {
        assertEquals(
            ControlFrame(ControlKind.ERROR, 5, 40, "Exception e"),
            handlerFrame(5, 40, "catch (Exception e) { log(); }"),
        )
    }

    private fun ifAt(
        text: String,
        childStart: Int,
        childEnd: Int,
        role: ControlNode,
        callOffset: Int,
        inner: MutableList<ControlFrame> = mutableListOf(),
        elseBefore: Boolean = false,
        start: Int = 0,
    ) = ifFrame(text, start, text.substring(childStart, childEnd), start + childStart, role, start + callOffset, inner) { elseBefore }

    @Test fun `if then branch is a frame but the condition is not`() {
        val text = "if (ready) { go(); }"
        val body = text.indexOf("{")
        assertEquals(
            ControlFrame(ControlKind.BRANCH, 0, 0, "ready", false, "ready"),
            ifAt(text, body, text.length, BLOCK, text.indexOf("go")),
        )
        assertNull(ifAt(text, text.indexOf("("), body, OTHER, text.indexOf("ready")))
    }

    @Test fun `else branch has an empty label and is otherwise`() {
        val text = "if (ready) { go(); } else { stop(); }"
        val elseBody = text.indexOf("{ stop")
        assertEquals(
            ControlFrame(ControlKind.BRANCH, 0, elseBody, "", true, "ready"),
            ifAt(text, elseBody, text.length, BLOCK, text.indexOf("stop"), elseBefore = true),
        )
        // A child starting with the keyword, as in Kotlin, is an else too.
        val kotlin = "if (ready) go() else stop()"
        val branch = kotlin.indexOf("else")
        assertEquals(
            ControlFrame(ControlKind.BRANCH, 0, branch, "", true, "ready"),
            ifAt(kotlin, branch, kotlin.length, OTHER, kotlin.indexOf("stop")),
        )
    }

    @Test fun `python parts`() {
        val text = "if a:\n    x()\nelif b:\n    y()\nelse:\n    z()"
        val elif = text.indexOf("elif")
        val other = text.indexOf("else:")
        assertEquals(ControlFrame(ControlKind.BRANCH, 0, 0, "a", false, "a"), ifAt(text, 0, elif, IF_PART, text.indexOf("x()")))
        assertNull(ifAt(text, 0, elif, IF_PART, 3))
        assertEquals(ControlFrame(ControlKind.BRANCH, 0, elif, "b", false, "a"), ifAt(text, elif, other, IF_PART, text.indexOf("y()")))
        assertEquals(
            ControlFrame(ControlKind.BRANCH, 0, other, "", true, "a"),
            ifAt(text, other, text.length, ELSE_PART, text.indexOf("z()")),
        )
    }

    @Test fun `else if with a call in its condition runs on that branch`() {
        val text = "if (a) { x(); } else if (probe()) { y(); }"
        val elseIf = text.indexOf("else if")
        val nested = text.indexOf("if (probe")
        val frame = ifAt(text, elseIf, text.length, OTHER, text.indexOf("probe"), elseBefore = true)
        assertEquals(ControlFrame(ControlKind.BRANCH, 0, nested, "probe()", false, "a"), frame)
    }

    @Test fun `else if chain moves the inner frame to the enclosing construct`() {
        val text = "if (a) { x(); } else if (b) { y(); }"
        val elseIf = text.indexOf("else if")
        val nested = text.indexOf("if (b)")
        val inner = mutableListOf(ControlFrame(ControlKind.BRANCH, nested, nested, "b", false, "b"))
        assertNull(ifAt(text, elseIf, text.length, OTHER, text.indexOf("y()"), inner, elseBefore = true))
        assertEquals(listOf(ControlFrame(ControlKind.BRANCH, 0, nested, "b", false, "a")), inner)
    }

    @Test fun `else block with a nested if inside stays a plain else`() {
        val text = "if (a) { x(); } else { if (b) { y(); } }"
        val elseBlock = text.indexOf("{ if")
        assertEquals(
            ControlFrame(ControlKind.BRANCH, 0, elseBlock, "", true, "a"),
            ifAt(text, elseBlock, text.length, BLOCK, text.indexOf("y()"), elseBefore = true),
        )
    }

    private fun conditionalAt(
        parts: List<String>,
        index: Int,
        start: Int,
        childStart: Int,
    ) = conditionalFrame(
        parts,
        index,
        start,
        childStart,
        matchesToken = { part, token -> part == token },
        partText = { part ->
            check(part != "go()" && part != "stop()") { "Read conditional branch text: $part" }
            part
        },
    )

    @Test fun `ternary branches`() {
        val parts = listOf("ready", " ", "?", " ", "go()", " ", ":", " ", "stop()")
        assertEquals(
            ControlFrame(ControlKind.BRANCH, 7, 7, "ready", false, "ready"),
            conditionalAt(parts, 4, 7, 20),
        )
        assertEquals(ControlFrame(ControlKind.BRANCH, 7, 30, "", true, "ready"), conditionalAt(parts, 8, 7, 30))
        assertNull(conditionalAt(parts, 0, 7, 7))
    }

    @Test fun `python conditional expression branches`() {
        val parts = listOf("go()", " ", "if", " ", "ready", " ", "else", " ", "stop()")
        assertEquals(ControlFrame(ControlKind.BRANCH, 0, 0, "ready", false, "ready"), conditionalAt(parts, 0, 0, 0))
        assertEquals(ControlFrame(ControlKind.BRANCH, 0, 20, "", true, "ready"), conditionalAt(parts, 8, 0, 20))
        assertNull(conditionalAt(parts, 4, 0, 10))
    }

    @Test fun `not a conditional without both tokens`() {
        assertNull(conditionalAt(listOf("a", "?", "b"), 0, 0, 0))
        assertNull(conditionalAt(listOf("a", "else", "b"), 2, 0, 0))
        assertNull(conditionalAt(emptyList(), 0, 0, 0))
    }

    @Test fun `switch subject and cases`() {
        assertEquals("kind", switchSubject("switch (kind) { case 1: go(); }"))
        assertNull(switchSubject("{ }"))
        assertEquals(ControlFrame(ControlKind.CASE, 3, 20, "1", false, "kind"), caseFrame(3, "case 1: go();", 20, "kind"))
        assertEquals(ControlFrame(ControlKind.CASE, 3, 20, "", true, "kind"), caseFrame(3, "  default: stop();", 20, "kind"))
        assertEquals(ControlFrame(ControlKind.CASE, 3, 20, "", true, null), caseFrame(3, "else -> stop()", 20, null))
        assertEquals(ControlFrame(ControlKind.CASE, 3, 20, "", true, null), caseFrame(3, "case _:", 20, null))
        assertEquals(ControlFrame(ControlKind.CASE, 3, 20, "", true, null), caseFrame(3, "-> stop()", 20, null))
        assertEquals(ControlFrame(ControlKind.CASE, 3, 20, "defaults", false, null), caseFrame(3, "defaults -> x()", 20, null))
    }

    private fun steps(vararg steps: Triple<ControlNode, Boolean, Boolean>) =
        steps.asSequence().map { (role, handler, last) -> ExitStep(role, { handler }, { last }) }

    private fun step(
        role: ControlNode,
        handler: Boolean = false,
        last: Boolean = true,
    ) = Triple(role, handler, last)

    @Test fun `an exit ends a branch only when it is last all the way up to the construct`() {
        assertTrue(endsBranch(steps(step(BLOCK), step(IF_PART), step(IF))))
        assertTrue(endsBranch(steps(step(BLOCK), step(ELSE_PART), step(IF))))
        assertTrue(endsBranch(steps(step(BLOCK), step(HANDLER), step(TRY, handler = true))))
        assertTrue(endsBranch(steps(step(CASE), step(SWITCH))))
        assertTrue(endsBranch(steps(step(IF))))
        assertTrue(endsBranch(steps(step(SWITCH))))
        assertTrue(endsBranch(emptySequence()))
        assertFalse(endsBranch(steps(step(BLOCK, last = false), step(IF))))
        assertFalse(endsBranch(steps(step(CASE, last = false), step(SWITCH))))
        assertFalse(endsBranch(steps(step(BLOCK), step(TRY, handler = false))))
        assertFalse(endsBranch(steps(step(BLOCK), step(LOOP), step(IF))))
        assertFalse(endsBranch(steps(step(OTHER), step(IF))))
    }

    @Test fun `exits end a branch only inside a non loop frame`() {
        assertFalse(endsInBranch(emptyList()))
        assertFalse(endsInBranch(listOf(ControlFrame(ControlKind.BRANCH, 0, 0, "a"), ControlFrame(ControlKind.LOOP, 1, 1, "for"))))
        assertTrue(endsInBranch(listOf(ControlFrame(ControlKind.LOOP, 1, 1, "for"), ControlFrame(ControlKind.BRANCH, 2, 2, "a"))))
        assertTrue(endsInBranch(listOf(ControlFrame(ControlKind.ERROR, 0, 0, "e"))))
        assertTrue(endsInBranch(listOf(ControlFrame(ControlKind.CASE, 0, 0, "1"))))
    }
}
