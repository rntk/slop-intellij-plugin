package dev.insight.callgraph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiWhiteSpace
import dev.insight.callgraph.ControlNode.CASE
import dev.insight.callgraph.ControlNode.CONDITIONAL
import dev.insight.callgraph.ControlNode.HANDLER
import dev.insight.callgraph.ControlNode.IF
import dev.insight.callgraph.ControlNode.LABEL
import dev.insight.callgraph.ControlNode.LAMBDA
import dev.insight.callgraph.ControlNode.LOOP
import dev.insight.callgraph.ControlNode.SWITCH
import dev.insight.callgraph.ControlNode.TRY
import dev.insight.core.textPrefix
import dev.insight.graph.CallGraphResult
import dev.insight.graph.CallOperation
import dev.insight.graph.CallSite
import dev.insight.graph.ControlFrame
import dev.insight.graph.ControlText
import dev.insight.graph.ExitSite
import dev.insight.graph.SourceSite
import dev.insight.graph.SymbolKind
import dev.insight.graph.declarationKind
import dev.insight.graph.declarationSource
import dev.insight.graph.sourceOrder

/**
 * Finds call sites and surrounding conditions, loops and error handlers. Language adapters recognize the structures.
 * Their labels come from the source. The rules that need no PSI are in `ControlStructure.kt`.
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
            val element = result.element(id) ?: continue
            ProjectGraphAnalyzer.key(element)?.let { targets.putIfAbsent(it, id) }
        }

        fun target(call: PsiElement): Int? {
            // Synthetic targets (such as implicit constructors) map to the nearest enclosing declaration.
            var current: PsiElement? = declarationSource(call)
            while (current != null && current !is PsiFile) {
                ProjectGraphAnalyzer.key(current)?.let { return targets[it] }
                current = current.parent
            }
            return null
        }
        val sites = LinkedHashMap<Int, List<SourceSite>>()
        for (id in callers.distinct()) {
            val function = result.element(id) ?: continue
            val supports = supportsOf(function, supportByFile)
            val found = mutableListOf<SourceSite>()
            walk(function, supports) { element ->
                val called =
                    supports
                        .firstNotNullOfOrNull { it.callSite(element) }
                        ?.targets
                        .orEmpty()
                        .mapNotNull(::target)
                        .distinct()
                for (callee in called.filter { it != id }) {
                    found +=
                        CallSite(
                            callee,
                            element.textRange.endOffset,
                            frames(element, function, supports),
                            element.textPrefix(600),
                            element.textRange.startOffset,
                        )
                }
                exit(element, function, supports)?.let(found::add)
            }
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
                            CallSite(callee, occurrence.endOffset, occurrence.frames, startOffset = occurrence.startOffset)
                        }
                    }.toMutableList<SourceSite>()
            result.element(id)?.let { function ->
                val supports = supportsOf(function, supportByFile)
                walk(function, supports) { element -> exit(element, function, supports)?.let(found::add) }
            }
            found.sortedWith(sourceOrder)
        }
    }

    private fun CallGraphResult.element(id: Int): PsiElement? = pointers.getOrNull(id)?.element?.takeIf { it.isValid }

    private fun supportsOf(
        function: PsiElement,
        supportByFile: MutableMap<PsiFile, List<CallGraphLanguageSupport>>,
    ): List<CallGraphLanguageSupport> = function.containingFile?.let { supportByFile.getOrPut(it, it::callGraphSupports) }.orEmpty()

    /**
     * Calls [visit] for [function] and the elements below it in source order, except comments and everything inside
     * nested functions and classes, which are analyzed on their own.
     */
    private fun walk(
        function: PsiElement,
        supports: List<CallGraphLanguageSupport>,
        visit: (PsiElement) -> Unit,
    ) {
        function.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    if (element is PsiComment) return
                    if (element !== function && isNested(element, supports)) return
                    visit(element)
                    super.visitElement(element)
                }
            },
        )
    }

    private fun isNested(
        element: PsiElement,
        supports: List<CallGraphLanguageSupport>,
    ) = declarationKind(element, supports).let { it == SymbolKind.FUNCTION || it == SymbolKind.CLASS }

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
            val frame =
                when (controlNode(parent, supports)) {
                    IF -> ifFrame(parent, child, callStart, inner, supports)
                    CONDITIONAL -> conditionalFrame(parent, child)
                    SWITCH -> switchFrame(parent, path, supports)
                    TRY ->
                        if (controlNode(child, supports) == HANDLER) {
                            handlerFrame(parent.textRange.startOffset, child.textRange.startOffset, child.text)
                        } else {
                            null
                        }
                    LOOP -> loopFrame(parent.text, parent.textRange.startOffset, callStart)
                    else -> null
                }
            frame?.let(inner::add)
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
        val keyword = exitKeyword(controlNode(element, supports)) ?: return null
        val path = generateSequence(element.parent) { it.parent }.takeWhile { it !== function && it !is PsiFile }.toList()
        if (path.lastOrNull()?.parent !== function) return null
        val roles = path.map { controlNode(it, supports) }
        if (LAMBDA in roles) return null
        // Up through blocks, where the exit must be the last statement, to the branch or case it ends.
        val steps =
            path.indices.asSequence().map { i ->
                val child = if (i == 0) element else path[i - 1]
                ExitStep(roles[i], { controlNode(child, supports) == HANDLER }, { lastStatement(path[i]) === child })
            }
        if (!endsBranch(steps)) return null
        val frames = frames(element, function, supports)
        if (!endsInBranch(frames)) return null
        return ExitSite(element.textRange.endOffset, frames, keyword, ControlText.clip(element.text.trim()))
    }

    /** The last child of [element] other than whitespace, comments and closing `}` or `;`. */
    private fun lastStatement(element: PsiElement): PsiElement? =
        generateSequence(element.lastChild) { it.prevSibling }.firstOrNull { child ->
            child !is PsiWhiteSpace &&
                child !is PsiComment &&
                !(child.firstChild == null && child.text.trim().let { it.isEmpty() || it == "}" || it == ";" })
        }

    private fun ifFrame(
        construct: PsiElement,
        child: PsiElement,
        callStart: Int,
        inner: MutableList<ControlFrame>,
        supports: List<CallGraphLanguageSupport>,
    ): ControlFrame? =
        ifFrame(
            construct.text,
            construct.textRange.startOffset,
            child.text,
            child.textRange.startOffset,
            controlNode(child, supports),
            callStart,
            inner,
        ) { generateSequence(child.prevSibling) { it.prevSibling }.any { it.firstChild == null && it.text == "else" } }

    private fun conditionalFrame(
        construct: PsiElement,
        child: PsiElement,
    ): ControlFrame? {
        val parts = generateSequence(construct.firstChild) { it.nextSibling }.toList()
        return conditionalFrame(
            parts,
            parts.indexOf(child),
            construct.textRange.startOffset,
            child.textRange.startOffset,
            matchesToken = { part, token -> part.firstChild == null && part.textMatches(token) },
            partText = { it.text },
        )
    }

    /** The case holding the call, or null when the call is in the subject. [path] runs from the call up to the switch's child. */
    private fun switchFrame(
        construct: PsiElement,
        path: List<PsiElement>,
        supports: List<CallGraphLanguageSupport>,
    ): ControlFrame? {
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
        return caseFrame(construct.textRange.startOffset, case.text, case.textRange.startOffset, switchSubject(construct.text))
    }

    private fun controlNode(
        element: PsiElement,
        supports: List<CallGraphLanguageSupport>,
    ): ControlNode =
        supports.firstNotNullOfOrNull { (it as? CallGraphPsiSupport)?.controlNode(element) }
            ?: inferControlNode(words(element)) { element.text }

    internal fun words(element: PsiElement): Set<String> = classWords(element.javaClass.simpleName)
}
