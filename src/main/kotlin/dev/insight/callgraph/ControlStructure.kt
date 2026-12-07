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
import dev.insight.graph.ControlText

/*
 * PSI-free rules behind CallSiteAnalyzer: what role an element has from its class name and text, and which frames or
 * exits follow from the text of a construct. Offsets are absolute source offsets, texts are element texts.
 */

private val CAMEL = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

/** Words of parts of a construct rather than the construct (`PyIfPart`, `KtWhenEntry`, `…ForControlStructureBody`). */
private val PARTS =
    setOf("Part", "Clause", "Entry", "Label", "Labeled", "Rule", "Condition", "Body", "Section", "Block", "List", "Node")
private val SWITCHES = setOf("Switch", "When", "Match", "Select")
private val CASES = setOf("Case", "Entry", "Clause", "Rule")
private val LOOPS = setOf("For", "Foreach", "While", "Loop")
private val EXITS = setOf("Return", "Throw", "Raise")

/** Words of lambdas and function literals, whose `return` leaves them rather than the enclosing function. */
private val LAMBDAS = setOf("Lambda", "Function", "Closure")

/** Camel-case words of a PSI class name without the `Impl` suffix: `PsiIfStatementImpl` is `Psi`, `If`, `Statement`. */
internal fun classWords(simpleName: String): Set<String> = simpleName.removeSuffix("Impl").split(CAMEL).toSet()

/**
 * The role of an element known only by the [words] of its class name. [text] is read only for exits, where the first
 * word of the source tells `return` from `throw` and a labeled `return@` (which leaves a lambda) from both.
 */
internal fun inferControlNode(
    words: Set<String>,
    text: () -> String,
): ControlNode =
    when {
        words.any { it in EXITS } -> exitNode(text().trimStart())
        words.any { it in LAMBDAS } && words.none { it in PARTS } -> LAMBDA
        "Catch" in words || "Except" in words && "Part" in words -> HANDLER
        "Else" in words && "Part" in words -> ELSE_PART
        "If" in words && "Part" in words -> IF_PART
        words.any { it in CASES } -> CASE
        "Label" in words || "Labeled" in words -> LABEL
        words.any { it in PARTS } -> BLOCK
        "If" in words -> IF
        "Conditional" in words -> CONDITIONAL
        words.any { it in SWITCHES } -> SWITCH
        "Try" in words -> TRY
        words.any { it in LOOPS } -> LOOP
        else -> OTHER
    }

private fun exitNode(text: String): ControlNode =
    when (text.takeWhile { it.isLetter() }) {
        "return" -> if (text.startsWith("return@")) OTHER else RETURN
        "throw" -> THROW
        "raise" -> RAISE
        else -> OTHER
    }

/** The exit keyword of [node], or null when it is not an exit. */
internal fun exitKeyword(node: ControlNode): String? =
    when (node) {
        RETURN -> "return"
        THROW -> "throw"
        RAISE -> "raise"
        else -> null
    }

/** A loop frame once [callStart] is past the header, which holds the loop's own condition; `do … while (c)` reads as a repeat. */
internal fun loopFrame(
    loopText: String,
    start: Int,
    callStart: Int,
): ControlFrame? {
    val header = ControlText.header(loopText)
    if (callStart - start < header.end) return null
    val label =
        if (header.keyword == "do") "repeat while " + ControlText.clip(loopText.substringAfterLast("while")) else header.raw
    return ControlFrame(ControlKind.LOOP, start, start, label)
}

/** The frame for a call inside a `catch` or `except` of a `try`. */
internal fun handlerFrame(
    tryStart: Int,
    handlerStart: Int,
    handlerText: String,
) = ControlFrame(ControlKind.ERROR, tryStart, handlerStart, ControlText.header(handlerText).label)

/**
 * Branch of an `if` holding the call, or null when the call is in the condition. [constructText] is the whole `if` from
 * [start], [child] the construct's child holding the call, at [branch] with text [childText] and role [role].
 * [elseBefore] tells whether an `else` token precedes the child. An `else if` continues the enclosing chain: the frame
 * already recorded for the inner `if` in [inner] moves to this construct.
 */
internal fun ifFrame(
    constructText: String,
    start: Int,
    childText: String,
    branch: Int,
    role: ControlNode,
    callStart: Int,
    inner: MutableList<ControlFrame>,
    elseBefore: () -> Boolean,
): ControlFrame? {
    val first = ControlText.header(constructText)

    fun frame(
        at: Int,
        label: String,
        otherwise: Boolean = false,
    ) = ControlFrame(ControlKind.BRANCH, start, at, label, otherwise, first.label)
    // Python: if / elif / else parts.
    if (role == ELSE_PART) return frame(branch, "", otherwise = true)
    if (role == IF_PART) {
        val header = ControlText.header(childText)
        return if (callStart - branch < header.end) null else frame(branch, header.label)
    }
    val isElse = ControlText.startsWithWord(childText, "else") || elseBefore()
    if (!isElse) return if (callStart - start < first.end) null else frame(start, first.label)
    val rest = childText.trimStart().let { if (ControlText.startsWithWord(it, "else")) it.removePrefix("else").trimStart() else it }
    if (!ControlText.startsWithWord(rest, "if")) return frame(branch, "", otherwise = true)
    val nested = branch + childText.length - rest.length
    val last = inner.lastOrNull()
    if (last != null && last.kind == ControlKind.BRANCH && last.construct == nested) {
        inner[inner.lastIndex] = last.copy(construct = start, subject = first.label)
        return null
    }
    // The call is in the condition of the `else if`: it runs on that branch.
    return frame(nested, ControlText.header(rest).label)
}

/**
 * `c ? a : b` and Python's `a if c else b`: the branch of the conditional starting at [start] that holds the child at
 * [index] of [parts] (starting at [childStart]), or null for the condition or when [parts] show neither form.
 * [matchesToken] identifies delimiters, and [partText] reads only the parts needed for the condition label.
 */
internal fun <T> conditionalFrame(
    parts: List<T>,
    index: Int,
    start: Int,
    childStart: Int,
    matchesToken: (T, String) -> Boolean,
    partText: (T) -> String,
): ControlFrame? {
    fun token(text: String) = parts.indexOfFirst { matchesToken(it, text) }

    val question = token("?")
    val colon = token(":")
    val keyword = token("if")
    val otherwise = token("else")
    val (thenRange, conditionStart, conditionEnd) =
        when {
            question in 0 until colon -> Triple(question + 1 until colon, 0, question)
            keyword in 0 until otherwise -> Triple(0 until keyword, keyword + 1, otherwise)
            else -> return null
        }
    val inThenBranch = index in thenRange
    if (!inThenBranch && index <= maxOf(colon, otherwise)) return null

    val condition = ControlText.clip(parts.subList(conditionStart, conditionEnd).joinToString("", transform = partText))
    return if (inThenBranch) {
        ControlFrame(ControlKind.BRANCH, start, start, condition, subject = condition)
    } else {
        ControlFrame(ControlKind.BRANCH, start, childStart, "", true, condition)
    }
}

/** What a `when`, `switch` or `match` starting with [constructText] examines, if anything. */
internal fun switchSubject(constructText: String): String? = ControlText.header(constructText).label.takeIf { it.isNotEmpty() }

/** The frame of the case with source [caseText] at [caseStart] in the switch at [start]; `default`, `else` and `_` are the otherwise case. */
internal fun caseFrame(
    start: Int,
    caseText: String,
    caseStart: Int,
    subject: String?,
): ControlFrame {
    val text = caseText.trimStart()
    val header = ControlText.header(text)
    val otherwise =
        ControlText.startsWithWord(text, "default") ||
            ControlText.startsWithWord(text, "else") ||
            header.label == "_" ||
            header.label.isEmpty()
    return ControlFrame(ControlKind.CASE, start, caseStart, if (otherwise) "" else header.label, otherwise, subject)
}

/**
 * One step up from an exit towards the branch it ends: the [role] of the parent, whether the child below it is a
 * handler, and whether that child is the parent's last statement (asked only when the role needs it).
 */
internal class ExitStep(
    val role: ControlNode,
    val childIsHandler: () -> Boolean,
    val childIsLast: () -> Boolean,
)

/**
 * True when the exit below [path] (nearest parent first) is the last statement all the way up to the `if` branch, case
 * or `catch` that it ends. Anything else, such as a loop, a plain `try` block or an exit followed by more statements,
 * may go on and is not an exit.
 */
internal fun endsBranch(path: Sequence<ExitStep>): Boolean {
    for (step in path) {
        when (step.role) {
            IF, SWITCH -> return true
            TRY -> return step.childIsHandler()
            CASE -> return step.childIsLast()
            BLOCK, IF_PART, ELSE_PART, HANDLER -> if (!step.childIsLast()) return false
            else -> return false
        }
    }
    return true
}

/** True for frames that end a branch: a loop or no frame at all is not one, so the exit stays unmarked. */
internal fun endsInBranch(frames: List<ControlFrame>): Boolean = frames.lastOrNull()?.kind.let { it != null && it != ControlKind.LOOP }
