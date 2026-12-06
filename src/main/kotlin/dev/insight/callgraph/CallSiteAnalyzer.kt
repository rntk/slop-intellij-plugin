package dev.insight.callgraph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiWhiteSpace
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
import dev.insight.core.textPrefix
import dev.insight.graph.CallGraphResult
import dev.insight.graph.CallOperation
import dev.insight.graph.CallSite
import dev.insight.graph.ControlFrame
import dev.insight.graph.ControlKind
import dev.insight.graph.ControlText
import dev.insight.graph.ExitSite
import dev.insight.graph.SourceSite
import dev.insight.graph.SymbolKind
import dev.insight.graph.sourceOrder

/**
 * Finds call sites and surrounding conditions, loops and error handlers. Language adapters recognize the structures.
 * Their labels come from the source.
 */
object CallSiteAnalyzer {
    /**
     * Read action only. Call sites in each of [callers] whose callee is one of [callees], and the exits ending branches
     * in [sourceOrder]. Calls inside nested functions and classes belong to those and are left out.
     */
    fun collect(
        result: CallGraphResult,
        callers: Collection<Int>,
        callees: Collection<Int>,
    ): Map<Int, List<SourceSite>> {
        val supportByFile = mutableMapOf<PsiFile, List<CallGraphLanguageSupport>>()
        // Project snapshots already contain source locations and resolution evidence. Never resolve these calls again.
        if (result.graph.projectGraph) return collectSnapshot(result, callers, callees.toSet(), supportByFile)
        val targets = HashMap<Triple<String, Int, SymbolKind>, Int>()
        for (id in callees) {
            val element =
                result.pointers
                    .getOrNull(id)
                    ?.element
                    ?.takeIf { it.isValid } ?: continue
            ProjectGraphAnalyzer.key(element)?.let { targets.putIfAbsent(it, id) }
        }

        fun target(call: PsiElement): Int? {
            // Synthetic targets (such as implicit constructors) map to the nearest enclosing declaration.
            var current: PsiElement? = ProjectGraphAnalyzer.source(call)
            while (current != null && current !is PsiFile) {
                ProjectGraphAnalyzer.key(current)?.let { return targets[it] }
                current = current.parent
            }
            return null
        }
        val sites = LinkedHashMap<Int, List<SourceSite>>()
        for (id in callers.distinct()) {
            val function =
                result.pointers
                    .getOrNull(id)
                    ?.element
                    ?.takeIf { it.isValid } ?: continue
            val supports = function.containingFile?.let { supportByFile.getOrPut(it, it::callGraphSupports) }.orEmpty()
            val found = mutableListOf<SourceSite>()
            function.accept(
                object : PsiRecursiveElementWalkingVisitor() {
                    override fun visitElement(element: PsiElement) {
                        ProgressManager.checkCanceled()
                        if (element is PsiComment) return
                        if (element !== function &&
                            ProjectGraphAnalyzer.kind(element, supports).let { it == SymbolKind.FUNCTION || it == SymbolKind.CLASS }
                        ) {
                            return
                        }
                        val callees =
                            supports
                                .firstNotNullOfOrNull { it.callSite(element) }
                                ?.targets
                                .orEmpty()
                                .mapNotNull(::target)
                                .distinct()
                        for (callee in callees) {
                            if (callee !=
                                id
                            ) {
                                found +=
                                    CallSite(
                                        callee,
                                        element.textRange.endOffset,
                                        frames(element, function, supports),
                                        element.textPrefix(600),
                                        element.textRange.startOffset,
                                    )
                            }
                        }
                        exit(element, function, supports)?.let(found::add)
                        super.visitElement(element)
                    }
                },
            )
            sites[id] = found.sortedWith(sourceOrder)
        }
        return sites
    }

    private fun collectSnapshot(
        result: CallGraphResult,
        callers: Collection<Int>,
        callees: Set<Int>,
        supportByFile: MutableMap<PsiFile, List<CallGraphLanguageSupport>>,
    ): Map<Int, List<SourceSite>> {
        val byScope = result.occurrences.filter { it.operation == CallOperation.INVOKE }.groupBy { it.scope }
        return callers.distinct().associateWith { id ->
            val found =
                byScope[id]
                    .orEmpty()
                    .flatMap { occurrence ->
                        occurrence.displayTargets.filter { it in callees && it != id }.map { callee ->
                            CallSite(callee, occurrence.endOffset, occurrence.frames, occurrence.text, occurrence.startOffset)
                        }
                    }.toMutableList<SourceSite>()
            val function =
                result.pointers
                    .getOrNull(id)
                    ?.element
                    ?.takeIf { it.isValid }
            val supports = function?.containingFile?.let { supportByFile.getOrPut(it, it::callGraphSupports) }.orEmpty()
            function?.accept(
                object : PsiRecursiveElementWalkingVisitor() {
                    override fun visitElement(element: PsiElement) {
                        ProgressManager.checkCanceled()
                        if (element is PsiComment) return
                        if (element !== function &&
                            ProjectGraphAnalyzer.kind(element, supports).let { it == SymbolKind.FUNCTION || it == SymbolKind.CLASS }
                        ) {
                            return
                        }
                        exit(element, function, supports)?.let(found::add)
                        super.visitElement(element)
                    }
                },
            )
            found.sortedWith(sourceOrder)
        }
    }

    /** Control structures between [call] and [function], outermost first. */
    internal fun frames(
        call: PsiElement,
        function: PsiElement,
        supports: List<CallGraphLanguageSupport> = call.containingFile?.callGraphSupports().orEmpty(),
    ): List<ControlFrame> {
        val inner = mutableListOf<ControlFrame>()
        val path = mutableListOf(call)
        val callStart = call.textRange.startOffset
        var parent = call.parent
        while (parent != null && parent !== function && parent !is PsiFile) {
            val child = path.last()
            when (controlNode(parent, supports)) {
                IF -> ifFrame(parent, child, callStart, inner, supports)?.let(inner::add)
                CONDITIONAL -> conditionalFrame(parent, child)?.let(inner::add)
                SWITCH -> switchFrame(parent, path, supports)?.let(inner::add)
                TRY ->
                    if (controlNode(child, supports) == HANDLER) {
                        inner +=
                            ControlFrame(
                                ControlKind.ERROR,
                                parent.textRange.startOffset,
                                child.textRange.startOffset,
                                ControlText.header(child.text).label,
                            )
                    }
                LOOP -> {
                    val start = parent.textRange.startOffset
                    val text = parent.text
                    val header = ControlText.header(text)
                    if (callStart - start >= header.end) {
                        val label =
                            if (header.keyword == "do") {
                                "repeat while " + ControlText.clip(text.substringAfterLast("while"))
                            } else {
                                header.raw
                            }
                        inner += ControlFrame(ControlKind.LOOP, start, start, label)
                    }
                }
                else -> {}
            }
            path += parent
            parent = parent.parent
        }
        return inner.asReversed()
    }

    /**
     * [element] as an exit when it is a `return`, `throw` or `raise` ending a branch of an `if`, a case of a
     * `when`/`switch`/`match` or a `catch`/`except`: that branch then certainly leaves [function]. Anything less certain
     * is left out, so the chart never ends a path that may go on: an exit inside an expression (`x ?: return`), followed
     * by other statements, ending a loop body or a `try` block, or leaving a lambda rather than [function].
     */
    internal fun exit(
        element: PsiElement,
        function: PsiElement,
        supports: List<CallGraphLanguageSupport> = element.containingFile?.callGraphSupports().orEmpty(),
    ): ExitSite? {
        val keyword =
            when (controlNode(element, supports)) {
                RETURN -> "return"
                THROW -> "throw"
                RAISE -> "raise"
                else -> return null
            }
        val path = generateSequence(element.parent) { it.parent }.takeWhile { it !== function && it !is PsiFile }.toList()
        if (path.lastOrNull()?.parent !== function || path.any { controlNode(it, supports) == LAMBDA }) return null
        // Up through blocks, where the exit must be the last statement, to the branch or case it ends.
        var child = element
        for (parent in path) {
            when (controlNode(parent, supports)) {
                IF, SWITCH -> break
                TRY -> if (controlNode(child, supports) == HANDLER) break else return null
                CASE -> if (lastStatement(parent) === child) break else return null
                BLOCK, IF_PART, ELSE_PART, HANDLER -> if (lastStatement(parent) !== child) return null
                else -> return null
            }
            child = parent
        }
        val frames = frames(element, function, supports)
        if (frames.lastOrNull()?.kind.let { it == null || it == ControlKind.LOOP }) return null
        return ExitSite(element.textRange.endOffset, frames, keyword, ControlText.clip(element.text.trim()))
    }

    /** The last child of [element] other than whitespace, comments and closing `}` or `;`. */
    private fun lastStatement(element: PsiElement): PsiElement? =
        generateSequence(element.lastChild) { it.prevSibling }.firstOrNull { child ->
            child !is PsiWhiteSpace &&
                child !is PsiComment &&
                !(child.firstChild == null && child.text.trim().let { it.isEmpty() || it == "}" || it == ";" })
        }

    /**
     * Branch of an `if` holding the call, or null when the call is in the condition. An `else if` continues the
     * enclosing chain: the frame already recorded for the inner `if` moves to this construct.
     */
    private fun ifFrame(
        construct: PsiElement,
        child: PsiElement,
        callStart: Int,
        inner: MutableList<ControlFrame>,
        supports: List<CallGraphLanguageSupport>,
    ): ControlFrame? {
        val start = construct.textRange.startOffset
        val branch = child.textRange.startOffset
        val first = ControlText.header(construct.text)

        fun frame(
            branch: Int,
            label: String,
            otherwise: Boolean = false,
        ) = ControlFrame(ControlKind.BRANCH, start, branch, label, otherwise, first.label)
        // Python: if / elif / else parts.
        val role = controlNode(child, supports)
        if (role == ELSE_PART) return frame(branch, "", otherwise = true)
        if (role == IF_PART) {
            val header = ControlText.header(child.text)
            return if (callStart - branch < header.end) null else frame(branch, header.label)
        }
        val text = child.text
        val isElse =
            ControlText.startsWithWord(text, "else") ||
                generateSequence(child.prevSibling) { it.prevSibling }.any { it.firstChild == null && it.text == "else" }
        if (!isElse) return if (callStart - start < first.end) null else frame(start, first.label)
        val rest = text.trimStart().let { if (ControlText.startsWithWord(it, "else")) it.removePrefix("else").trimStart() else it }
        if (!ControlText.startsWithWord(rest, "if")) return frame(branch, "", otherwise = true)
        val nested = branch + text.length - rest.length
        val last = inner.lastOrNull()
        if (last != null && last.kind == ControlKind.BRANCH && last.construct == nested) {
            inner[inner.lastIndex] = last.copy(construct = start, subject = first.label)
            return null
        }
        // The call is in the condition of the `else if`: it runs on that branch.
        return frame(nested, ControlText.header(rest).label)
    }

    /** `c ? a : b` and Python's `a if c else b`. */
    private fun conditionalFrame(
        construct: PsiElement,
        child: PsiElement,
    ): ControlFrame? {
        val start = construct.textRange.startOffset
        val parts = generateSequence(construct.firstChild) { it.nextSibling }.toList()
        val index = parts.indexOf(child)

        fun token(text: String) = parts.indexOfFirst { it.firstChild == null && it.text == text }

        fun text(
            from: Int,
            to: Int,
        ) = ControlText.clip(parts.subList(from, to).joinToString("") { it.text })
        val question = token("?")
        val colon = token(":")
        val keyword = token("if")
        val otherwise = token("else")
        val (thenFirst, thenEnd, condition) =
            when {
                question in 0 until colon -> Triple(question + 1, colon, text(0, question))
                keyword in 0 until otherwise -> Triple(0, keyword, text(keyword + 1, otherwise))
                else -> return null
            }
        return when {
            index in thenFirst until thenEnd -> ControlFrame(ControlKind.BRANCH, start, start, condition, subject = condition)
            index > maxOf(colon, otherwise) -> ControlFrame(ControlKind.BRANCH, start, child.textRange.startOffset, "", true, condition)
            else -> null
        }
    }

    /** The case holding the call, or null when the call is in the subject. [path] runs from the call up to the switch's child. */
    private fun switchFrame(
        construct: PsiElement,
        path: List<PsiElement>,
        supports: List<CallGraphLanguageSupport>,
    ): ControlFrame? {
        val start = construct.textRange.startOffset
        val subject = ControlText.header(construct.text).label.takeIf { it.isNotEmpty() }
        // A case element directly inside the switch or its body block.
        val case =
            path.asReversed().take(3).firstOrNull { element -> controlNode(element, supports) == CASE }
                // Java's `case X:` labels are siblings of the statements they guard.
                ?: path.asReversed().getOrNull(1)?.let { statement ->
                    generateSequence(statement.prevSibling) { it.prevSibling }.firstOrNull { label ->
                        controlNode(label, supports) == LABEL
                    }
                }
                ?: return null
        val text = case.text.trimStart()
        val header = ControlText.header(text)
        val otherwise =
            ControlText.startsWithWord(text, "default") ||
                ControlText.startsWithWord(text, "else") ||
                header.label == "_" ||
                header.label.isEmpty()
        return ControlFrame(ControlKind.CASE, start, case.textRange.startOffset, if (otherwise) "" else header.label, otherwise, subject)
    }

    private fun controlNode(
        element: PsiElement,
        supports: List<CallGraphLanguageSupport>,
    ): ControlNode = supports.firstNotNullOfOrNull { (it as? CallGraphPsiSupport)?.controlNode(element) } ?: inferredControlNode(element)

    private fun inferredControlNode(element: PsiElement): ControlNode {
        val words = words(element)
        return when {
            words.any { it in EXITS } ->
                when (element.text.trimStart().takeWhile { it.isLetter() }) {
                    "return" -> if (element.text.trimStart().startsWith("return@")) OTHER else RETURN
                    "throw" -> THROW
                    "raise" -> RAISE
                    else -> OTHER
                }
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
    }

    private val CAMEL = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

    internal fun words(element: PsiElement): Set<String> =
        element.javaClass.simpleName
            .removeSuffix("Impl")
            .split(CAMEL)
            .toSet()

    /** Words of elements that are parts of a construct rather than the construct (`PyIfPart`, `KtWhenEntry`, `…ForControlStructureBody`). */
    private val PARTS =
        setOf("Part", "Clause", "Entry", "Label", "Labeled", "Rule", "Condition", "Body", "Section", "Block", "List", "Node")
    private val SWITCHES = setOf("Switch", "When", "Match", "Select")
    private val CASES = setOf("Case", "Entry", "Clause", "Rule")
    private val LOOPS = setOf("For", "Foreach", "While", "Loop")
    private val EXITS = setOf("Return", "Throw", "Raise")

    /** Words of lambdas and function literals, whose `return` leaves them rather than the enclosing function. */
    private val LAMBDAS = setOf("Lambda", "Function", "Closure")
}
